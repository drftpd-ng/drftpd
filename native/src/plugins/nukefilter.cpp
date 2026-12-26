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

#include "nukefilter.h"

#include <algorithm>

namespace drftpd {

namespace {

bool endsWithGroup(const std::string &lowerName, const std::string &group) {
    return lowerName.ends_with("-" + lowerCase(group));
}

/** The years that a name may mean, from "-1999." or "-199x."; the last one of the name counts. */
std::optional<std::pair<int, int>> yearsOf(const std::string &name, std::string &text) {
    auto isDigit = [](char c) { return c >= '0' && c <= '9'; };
    auto isSeparator = [](char c) { return c == '-' || c == '.'; };
    for (bool isDecade : {false, true}) {
        for (size_t i = name.size(); i-- > 0;) { // at least one character before and after it
            if (i < 1 || i + 6 >= name.size() || !isSeparator(name[i]) || !isSeparator(name[i + 5])
                    || !std::all_of(&name[i + 1], &name[i + 4], isDigit)
                    || !(isDecade ? name[i + 4] == 'x' : isDigit(name[i + 4]))) {
                continue;
            }
            text = name.substr(i + 1, 4);
            int first = std::stoi(text.substr(0, 3)) * 10;
            int last = isDecade ? 9 : text[3] - '0';
            return std::pair(isDecade ? first : first + last, first + last);
        }
    }
    return std::nullopt;
}

} // namespace

// ---- the configuration ----

void NukeFilter::load(Host &host) {
    reload();
    _master.commands.after("MKD", 35, [this](Call &call, Reply &reply) { checkNew(call, reply); });
    host.every(std::chrono::seconds(1), [this] { nuke(); });
}

void NukeFilter::reload() {
    Properties config = Properties::loadConfig("plugins/nukefilter.conf");
    Settings settings;
    settings.user = trim(config.get("nuke.nuker", "drftpd"));
    for (const std::string &regex : split(trim(config.get("nuke.exempt.dirnames.regex", "")), ';')) {
        settings.exemptNames.emplace_back(regex);
    }
    for (const std::string &name : split(config.get("global.exempt.sections", ""), ';')) {
        settings.exemptSections.insert(trim(name));
    }
    if (equalsIgnoreCase(trim(config.get("global.enabled", "true")), "true")) {
        settings.global = filterFrom(config, "global.");
    }
    for (int i = 1; auto name = config.find(std::to_string(i) + ".section"); i++) {
        settings.sections.insert_or_assign(trim(*name), filterFrom(config, std::to_string(i) + "."));
    }
    std::lock_guard lock(_mutex);
    _settings = std::make_shared<const Settings>(std::move(settings));
}

NukeFilter::Filter NukeFilter::filterFrom(const Properties &config, const std::string &prefix) {
    auto integer = [&](const std::string &key, int fallback) {
        try {
            return int(parseLong(trim(config.get(prefix + key, ""))));
        } catch (const std::invalid_argument &) {
            return fallback;
        }
    };
    auto patterns = [&](const std::string &key) {
        std::vector<RegexElement> all;
        for (const Element &element : elementsFrom(config, prefix + key)) {
            all.push_back({Pattern(element.text), element.multiplier});
        }
        return all;
    };
    return {integer("nuke.delay", 120), elementsFrom(config, prefix + "filter.string"),
            elementsFrom(config, prefix + "enforce.string"), elementsFrom(config, prefix + "filter.group"),
            elementsFrom(config, prefix + "enforce.group"), patterns("filter.regex"), patterns("enforce.regex"),
            yearsFrom(config, prefix + "filter.year"), yearsFrom(config, prefix + "enforce.year"),
            integer("enforce.year.nukex", 3), integer("enforce.group.nukex", 3)};
}

/** <element>~<multiplier>;<element>;... */
std::vector<NukeFilter::Element> NukeFilter::elementsFrom(const Properties &config, const std::string &key) {
    std::vector<Element> elements;
    for (const std::string &item : split(trim(config.get(key, "")), ';')) {
        std::vector<std::string> parts = split(item, '~');
        if (item.empty()) {
            continue;
        }
        try {
            if (parts.size() > 2 || parts[0].empty()) {
                throw std::invalid_argument(item);
            }
            elements.push_back({parts[0], parts.size() == 2 ? int(parseLong(trim(parts[1]))) : 3});
        } catch (const std::invalid_argument &) {
            logError("nukefilter.conf: " + key + " has an invalid element: " + item);
        }
    }
    return elements;
}

std::vector<NukeFilter::YearRange> NukeFilter::yearsFrom(const Properties &config, const std::string &key) {
    std::vector<YearRange> ranges;
    for (const Element &element : elementsFrom(config, key)) {
        try {
            std::vector<std::string> years = split(element.text, '-');
            int first = int(parseLong(trim(years.front()))), last = int(parseLong(trim(years.back())));
            if (years.size() > 2) {
                throw std::invalid_argument(element.text);
            }
            ranges.push_back({std::min(first, last), std::max(first, last), element.multiplier});
        } catch (const std::invalid_argument &) {
            logError("nukefilter.conf: " + key + " has an invalid year: " + element.text);
        }
    }
    return ranges;
}

// ---- the check ----

std::optional<NukeFilter::Item> NukeFilter::check(const Filter &filter, const std::string &scope,
                                                  const std::string &name) {
    const std::string lower = lowerCase(name);
    auto found = [&](const char *kind, const std::string &reason, const std::string &element, int multiplier) {
        return Item{"", reason, element, scope + "." + kind + ".announce", multiplier, nowMillis() + int64_t(filter.delay) * 1000};
    };
    for (const Element &element : filter.filteredTexts) {
        if (lower.find(lowerCase(element.text)) != std::string::npos) {
            return found("filter.string", "directory.contains." + scope + ".banned.string", element.text, element.multiplier);
        }
    }
    for (const Element &element : filter.enforcedTexts) {
        if (lower.find(lowerCase(element.text)) == std::string::npos) {
            return found("enforce.string", "directory.is.missing." + scope + ".enforced.string", element.text, element.multiplier);
        }
    }
    for (const RegexElement &element : filter.filteredPatterns) {
        if (element.pattern.matches(name)) {
            return found("filter.regex", scope + ".filter.regex.matched", element.pattern.text(), element.multiplier);
        }
    }
    for (const RegexElement &element : filter.enforcedPatterns) {
        if (!element.pattern.matches(name)) {
            return found("enforce.regex", scope + ".enforce.regex.did.not.match", element.pattern.text(), element.multiplier);
        }
    }
    std::string year;
    if (auto years = yearsOf(name, year)) { // without a year these do not count
        auto isIn = [&](const YearRange &range) { return years->first <= range.last && years->second >= range.first; };
        auto filtered = std::find_if(filter.filteredYears.begin(), filter.filteredYears.end(), isIn);
        if (filtered != filter.filteredYears.end()) {
            return found("filter.year", scope + ".banned.year", year, filtered->multiplier);
        }
        if (!filter.enforcedYears.empty()
                && std::none_of(filter.enforcedYears.begin(), filter.enforcedYears.end(), isIn)) {
            return found("enforce.year", "failing.enforced.year.list", year, filter.yearMultiplier);
        }
    }
    auto isGroup = [&](const Element &element) { return endsWithGroup(lower, element.text); };
    auto filtered = std::find_if(filter.filteredGroups.begin(), filter.filteredGroups.end(), isGroup);
    if (filtered != filter.filteredGroups.end()) {
        return found("filter.group", scope + ".banned.group", filtered->text, filtered->multiplier);
    }
    if (!filter.enforcedGroups.empty()
            && std::none_of(filter.enforcedGroups.begin(), filter.enforcedGroups.end(), isGroup)) {
        return found("enforce.group", "failing.enforced.group.list", name.substr(name.rfind('-') + 1), filter.groupMultiplier);
    }
    return std::nullopt;
}

void NukeFilter::checkNew(Call &call, const Reply &reply) {
    if (reply.code != 257) {
        return;
    }
    std::shared_ptr<const Settings> settings;
    {
        std::lock_guard lock(_mutex);
        settings = _settings;
    }
    std::string path = _master.files.place(call.session.directory(), call.argument), name = nameOf(path);
    if (std::any_of(settings->exemptNames.begin(), settings->exemptNames.end(),
                    [&](const Pattern &pattern) { return pattern.matches(name); })) {
        return;
    }
    std::optional<Section> section = _master.sections()->of(path);
    if (section && section->path == path) {
        return; // that is no release
    }
    std::string sectionName = section ? section->name : "";
    std::optional<Item> item;
    if (settings->global && !settings->exemptSections.count(sectionName)) {
        item = check(*settings->global, "global", name);
    }
    auto own = settings->sections.find(sectionName);
    if (!item && own != settings->sections.end()) {
        item = check(own->second, "section", name);
    }
    if (item) {
        logInfo("Nukefilter will nuke " + path + " " + std::to_string(item->multiplier) + "X: " + item->reason + " ("
                + item->element + ")");
        item->path = path;
        _master.announce("nukefilter", path, [item = *item, delay = (item->time - nowMillis() + 500) / 1000,
                                              sectionName](Announcer &to) {
            to.say(item.announcement, {{"dir", nameOf(item.path)}, {"path", parentOf(item.path)},
                    {"delay", std::to_string(delay)}, {"section", sectionName}, {"element", item.element},
                    {"nukex", std::to_string(item.multiplier)}});
        });
        std::lock_guard lock(_mutex);
        _toNuke.push_back(std::move(*item));
    }
}

void NukeFilter::nuke() {
    std::vector<Item> due;
    std::string user;
    {
        std::lock_guard lock(_mutex);
        auto later = std::stable_partition(_toNuke.begin(), _toNuke.end(),
                                           [](const Item &item) { return item.time > nowMillis(); });
        due.assign(std::make_move_iterator(later), std::make_move_iterator(_toNuke.end()));
        _toNuke.erase(later, _toNuke.end());
        user = _settings->user;
    }
    for (const Item &item : due) {
        try {
            if (!_master.vfs.find(item.path) || _master.nukes.isApproved(item.path)
                    || nameOf(item.path).starts_with(Nukes::PREFIX)) {
                continue;
            }
            if (!_master.accounts.user(user)) {
                logError("Nukefilter can not nuke, there is no user " + user);
                continue;
            }
            _master.nukes.nuke(item.path, item.multiplier, item.reason, user);
        } catch (const std::exception &e) {
            logError("Nukefilter failed with " + item.path + ": " + e.what());
        }
    }
}

} // namespace drftpd
