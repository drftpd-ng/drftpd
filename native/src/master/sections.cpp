/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 2
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 */

#include "sections.h"

#include "vfs.h"

#include <algorithm>
#include <ctime>
#include <cstring>

namespace drftpd {

// ---- dates ----

DatePattern::DatePattern(const std::string &pattern, bool weekStartsOnMonday)
    : _weekStartsOnMonday(weekStartsOnMonday) {
    bool hasDate = false;
    for (size_t i = 0; i < pattern.size();) {
        char c = pattern[i];
        size_t end = i;
        if (c == '\'') { // quoted text, in which '' is a quote
            std::string text;
            for (end = i + 1;; end++) {
                if (end >= pattern.size()) {
                    throw std::runtime_error("the date pattern " + pattern + " has a quote without an end");
                }
                if (pattern[end] == '\'') {
                    if (pattern.compare(end, 2, "''") != 0 || end == i + 1) {
                        break;
                    }
                    end++;
                }
                text += pattern[end];
            }
            _parts.push_back({0, 0, end == i + 1 ? "'" : text});
            i = end + 1;
            continue;
        }
        if (!isalpha(static_cast<unsigned char>(c))) {
            _parts.push_back({0, 0, std::string(1, c)});
            i++;
            continue;
        }
        if (!strchr("yYMLdDwEuaHkKhms", c)) {
            throw std::runtime_error("the date pattern " + pattern + " has the letter " + c + ", which is not known");
        }
        end = std::min(pattern.find_first_not_of(c, i), pattern.size());
        _parts.push_back({c, end - i});
        hasDate = true;
        i = end;
    }
    if (!hasDate) {
        throw std::runtime_error("the date pattern '" + pattern + "' has no date");
    }
}

namespace {

int daysOf(int year) {
    return year % 4 == 0 && (year % 100 != 0 || year % 400 == 0) ? 366 : 365;
}

/** The week and the year that it belongs to. Week 1 is the first with at least so many days in the year. */
std::pair<int, int> weekOf(const tm &time, int firstDay, int minimalDays) {
    int year = time.tm_year + 1900, day = time.tm_yday;
    for (;;) {
        int january1 = ((time.tm_wday - (day % 7)) % 7 + 7) % 7;
        int before = (january1 - firstDay + 7) % 7;       // days of the first week that are in the last year
        int start = 7 - before >= minimalDays ? -before : 7 - before; // of week 1
        if (day < start) {
            year--;
            day += daysOf(year);
            continue;
        }
        int next = daysOf(year);
        int beforeNext = (january1 + next - firstDay + 7) % 7;
        int startNext = 7 - beforeNext >= minimalDays ? next - beforeNext : next + 7 - beforeNext;
        return day >= startNext ? std::pair((day - startNext) / 7 + 1, year + 1)
                                : std::pair((day - start) / 7 + 1, year);
    }
}

std::string padded(int number, size_t length) {
    std::string text = std::to_string(number);
    return text.size() < length ? std::string(length - text.size(), '0') + text : text;
}

} // namespace

std::string DatePattern::format(const tm &t) const {
    static const char *const MONTHS[] = {"January", "February", "March", "April", "May", "June", "July", "August",
            "September", "October", "November", "December"};
    static const char *const DAYS[] = {"Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"};
    auto [week, weekYear] = _weekStartsOnMonday ? weekOf(t, 1, 4) : weekOf(t, 0, 1);
    std::string result;
    for (const Part &part : _parts) {
        size_t n = part.length;
        auto name = [n](const std::string &full) { return n >= 4 ? full : full.substr(0, 3); };
        auto yearText = [n](int year) { return n == 2 ? padded(year % 100, 2) : padded(year, n); };
        switch (part.letter) {
            case 0: result += part.text; break;
            case 'y': result += yearText(t.tm_year + 1900); break;
            case 'Y': result += yearText(weekYear); break;
            case 'M':
            case 'L': result += n >= 3 ? name(MONTHS[t.tm_mon]) : padded(t.tm_mon + 1, n); break;
            case 'd': result += padded(t.tm_mday, n); break;
            case 'D': result += padded(t.tm_yday + 1, n); break;
            case 'w': result += padded(week, n); break;
            case 'E': result += name(DAYS[t.tm_wday]); break;
            case 'u': result += padded(t.tm_wday == 0 ? 7 : t.tm_wday, n); break;
            case 'a': result += t.tm_hour < 12 ? "AM" : "PM"; break;
            case 'H': result += padded(t.tm_hour, n); break;
            case 'k': result += padded(t.tm_hour == 0 ? 24 : t.tm_hour, n); break;
            case 'K': result += padded(t.tm_hour % 12, n); break;
            case 'h': result += padded(t.tm_hour % 12 == 0 ? 12 : t.tm_hour % 12, n); break;
            case 'm': result += padded(t.tm_min, n); break;
            case 's': result += padded(t.tm_sec, n); break;
        }
    }
    return result;
}

// ---- sections ----

std::shared_ptr<const Sections> Sections::load(const Properties &masterConfig) {
    auto sections = std::make_shared<Sections>();
    std::string manager = trim(masterConfig.get("sectionmanager", "org.drftpd.master.sections.def.SectionManager"));
    if (manager.find(".conf.") == std::string::npos) {
        return sections; // the top directories
    }
    sections->_isConfigured = true;
    Properties config = Properties::loadConfig("sections.conf");
    sections->_makesAll = config.isTrue("make.section.dirs", false);
    for (int i = 1;; i++) {
        std::string number = std::to_string(i);
        const std::string *name = config.find(number + ".name");
        if (!name) {
            break;
        }
        Configured configured;
        configured.section.name = *name;
        configured.section.path = resolvePath("/", trim(config.require(number + ".path")));
        configured.section.color = config.get(number + ".color", "15");
        std::string type = trim(config.get(number + ".type", "plain"));
        if (equalsIgnoreCase(type, "dated")) {
            try {
                configured.date.emplace(config.require(number + ".dated"), masterConfig.isTrue("european.cal", false));
            } catch (const std::exception &e) {
                throw std::runtime_error("The section " + *name + " in sections.conf: " + e.what());
            }
            configured.linkSuffix = config.require(number + ".now");
        } else if (!equalsIgnoreCase(type, "plain")) {
            throw std::runtime_error("The section " + *name + " in sections.conf has the unknown type " + type);
        }
        sections->_sections.push_back(std::move(configured));
    }
    return sections;
}

Section Sections::today(const Configured &configured) {
    Section section = configured.section;
    section.current = section.path;
    section.isDated = configured.date.has_value();
    if (configured.date) {
        time_t now = time(nullptr);
        tm local{};
        localtime_r(&now, &local);
        section.current = resolvePath(section.path, configured.date->format(local));
    }
    return section;
}

std::optional<Section> Sections::named(const std::string &name, Vfs &vfs) const {
    for (const Section &section : all(vfs)) {
        if (equalsIgnoreCase(section.name, name)) {
            return section;
        }
    }
    return std::nullopt;
}

std::vector<Section> Sections::all(Vfs &vfs) const {
    std::vector<Section> sections;
    if (_isConfigured) {
        for (const Configured &configured : _sections) {
            sections.push_back(today(configured));
        }
    } else {
        for (const Entry &entry : vfs.list("/")) {
            if (entry.isDirectory()) {
                sections.push_back({entry.name, entry.path, "15", entry.path, false});
            }
        }
    }
    std::stable_sort(sections.begin(), sections.end(), [](const Section &a, const Section &b) {
        return compareIgnoreCase(a.name, b.name) < 0;
    });
    return sections;
}

std::optional<Section> Sections::of(const std::string &directory) const {
    if (!_isConfigured) {
        std::string name = directory.substr(std::min<size_t>(1, directory.size()));
        name = name.substr(0, name.find('/'));
        return name.empty() ? std::nullopt : std::optional(Section{name, "/" + name, "15", "/" + name, false});
    }
    const Configured *best = nullptr;
    for (const Configured &configured : _sections) {
        const std::string &path = configured.section.path;
        bool isIn = path == "/" || directory == path
                || (directory.size() > path.size() && directory[path.size()] == '/'
                    && directory.compare(0, path.size(), path) == 0);
        if (isIn && (!best || path.size() > best->section.path.size())) {
            best = &configured;
        }
    }
    return best ? std::optional(today(*best)) : std::nullopt;
}

std::set<std::string> Sections::dates(const Section &section) const {
    std::set<std::string> dates;
    time_t now = time(nullptr);
    tm last{};
    localtime_r(&now, &last);
    last.tm_year += 1;
    time_t end = mktime(&last);
    for (const Configured &configured : _sections) {
        if (configured.section.name != section.name || !configured.date) {
            continue;
        }
        auto textAt = [&](int day, int hour) {
            tm time{};
            time.tm_year = 90;
            time.tm_mday = 1 + day;
            time.tm_hour = hour;
            time.tm_isdst = -1;
            return mktime(&time) > end ? "" : configured.date->format(time);
        };
        bool hasHours = textAt(0, 1) != textAt(0, 2) || textAt(0, 1) != textAt(0, 13);
        for (int day = 0; !textAt(day, 12).empty(); day++) {
            for (int hour = hasHours ? 0 : 12; hour < (hasHours ? 24 : 13); hour++) {
                dates.insert(textAt(day, hour));
            }
        }
    }
    dates.erase("");
    return dates;
}

void Sections::makeDirectories(Vfs &vfs) const {
    std::lock_guard lock(_mutex);
    for (Configured &configured : _sections) {
        Section section = today(configured);
        if (configured.made == section.current || (configured.made.empty() && !_makesAll && !configured.date)) {
            continue;
        }
        bool isFirst = configured.made.empty();
        configured.made = section.current;
        if (isFirst && !_makesAll) {
            continue; // from the next change of the date on
        }
        try {
            vfs.createDirectories(section.current);
            if (configured.date && !trim(configured.linkSuffix).empty()) {
                std::string link = "/" + section.name + configured.linkSuffix;
                std::optional<Entry> old = vfs.find(link);
                if (old && !old->isLink()) {
                    throw std::runtime_error(link + " exists, and is not a link");
                }
                if (old && old->target != section.current) {
                    vfs.remove(link);
                }
                if (!old || old->target != section.current) {
                    vfs.createLink(link, section.current, "drftpd", "drftpd");
                }
            }
        } catch (const std::exception &e) {
            logError("The directory of the section " + section.name + ": " + e.what());
        }
    }
}

} // namespace drftpd
