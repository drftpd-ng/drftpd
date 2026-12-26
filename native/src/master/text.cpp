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
#include "text.h"

#include "json.h"
#include "passwords.h"

#include <algorithm>
#include <charconv>
#include <cmath>
#include <ctime>
#include <filesystem>
#include <stdexcept>

namespace drftpd {

std::string formatBytes(int64_t bytes) {
    static const std::pair<char, double> UNITS[] = {
            {'E', 1e18}, {'P', 1e15}, {'T', 1e12}, {'G', 1e9}, {'M', 1e6}, {'K', 1e3}};
    for (auto [suffix, unit] : UNITS) {
        if (std::fabs(double(bytes)) >= unit) {
            char text[64];
            snprintf(text, sizeof text, "%.1f%cB", double(float(bytes) / float(unit)), suffix);
            return text;
        }
    }
    return std::to_string(bytes) + "B";
}

std::string formatDuration(int64_t millis) {
    auto two = [](int64_t n) { return (n > 9 ? "" : " ") + std::to_string(n); };
    const int64_t second = 1000, minute = 60 * second, hour = 60 * minute, day = 24 * hour;
    if (millis == 0) {
        return "0m 0s";
    }
    if (millis < minute) {
        return formatFloat(float(millis) / 1000) + "s";
    }
    if (millis < hour) {
        return std::to_string(millis / minute) + "m " + two(millis % minute / second) + "s";
    }
    if (millis < day) {
        return std::to_string(millis / hour) + "h " + two(millis % hour / minute) + "m";
    }
    return std::to_string(millis / day) + "d " + two(millis % day / hour) + "h";
}

std::string formatChecksum(int64_t checksum) {
    char text[32];
    snprintf(text, sizeof text, "%08llx", static_cast<unsigned long long>(checksum));
    return text;
}

std::string formatFloat(float value) {
    char buffer[64];
    std::string text(buffer, std::to_chars(buffer, buffer + sizeof buffer, value, std::chars_format::fixed).ptr);
    return text.find('.') == std::string::npos && std::isfinite(value) ? text + ".0" : text;
}

std::string formatTime(int64_t millis, const char *format, bool utc) {
    time_t seconds = time_t(millis / 1000 - (millis % 1000 < 0));
    tm fields{};
    utc ? gmtime_r(&seconds, &fields) : localtime_r(&seconds, &fields);
    char text[128];
    return std::string(text, strftime(text, sizeof text, format, &fields));
}

std::string formatDate(int64_t millis) {
    return formatTime(millis, "%a %b %d %H:%M:%S %Z %Y");
}

int64_t parseDate(const std::string &text) {
    tm fields{};
    const char *end = strptime(text.c_str(), "%Y-%m-%d", &fields);
    if (!end || *end) {
        throw std::invalid_argument("Unparseable date: \"" + text + "\"");
    }
    fields.tm_isdst = -1;
    return int64_t(mktime(&fields)) * 1000;
}

namespace {

size_t lengthOf(const std::string &utf8) {
    return size_t(std::count_if(utf8.begin(), utf8.end(), [](char c) { return (c & 0xC0) != 0x80; }));
}

std::string firstCharacters(const std::string &utf8, size_t count) {
    size_t pos = 0;
    while (count-- > 0 && pos < utf8.size()) {
        nextCodePoint(utf8, pos);
    }
    return utf8.substr(0, pos);
}

/** False when it is not "10", "-10" or "5.8". */
bool applyWidth(std::string &value, std::string options) {
    bool left = options.rfind('-', 0) == 0;
    options.erase(0, left);
    size_t point = options.find('.');
    std::string width = options.substr(0, point), most = point == std::string::npos ? "" : options.substr(point + 1);
    for (const std::string &number : {width, point == std::string::npos ? "0" : most}) {
        if (number.empty() || number.size() > 4 || number.find_first_not_of("0123456789") != std::string::npos) {
            return false;
        }
    }
    size_t length = lengthOf(value), wanted = size_t(std::stoi(width));
    if (!most.empty() && length > size_t(std::stoi(most))) {
        value = firstCharacters(value, size_t(std::stoi(most)));
    } else if (wanted > length) {
        value.insert(left ? value.size() : 0, wanted - length, ' ');
    }
    return true;
}

} // namespace

std::string fillTemplate(const std::string &text, const Values &values) {
    std::string result;
    for (size_t pos = 0; pos < text.size();) {
        size_t start = text.find("${", pos), end = start == std::string::npos ? start : text.find('}', start);
        if (end == std::string::npos) {
            result.append(text, pos);
            break;
        }
        result.append(text, pos, start - pos);
        std::string name = text.substr(start + 2, end - start - 2), options;
        size_t comma = name.find(',');
        if (comma != std::string::npos) {
            options = name.substr(comma + 1);
            name.resize(comma);
        }
        auto value = values.find(name);
        std::string filled = value == values.end() ? "[Unknown]" : value->second;
        if (comma != std::string::npos && !applyWidth(filled, options)) {
            filled = text.substr(start, end + 1 - start);
        }
        result += filled;
        pos = end + 1;
    }
    return result;
}

std::string configPath(const std::string &name) {
    const char *directory = getenv("DRFTPD_CONFIG_PATH");
    return (directory ? std::string(directory) + "/" : "") + "config/" + name;
}

std::string loadText(const std::string &name) {
    return loadConfigFile("themes/text/" + name);
}

std::string loadConfigFile(const std::string &name) {
    std::string path = configPath(name);
    return readFile(std::filesystem::exists(path) ? path : path + ".dist");
}

Theme::Theme(const std::string &directory) {
    std::vector<std::string> files;
    std::error_code error;
    for (const auto &entry : std::filesystem::recursive_directory_iterator(directory, error)) {
        files.push_back(entry.path().string());
    }
    if (error) {
        throw std::runtime_error("Cannot read " + directory + ": " + error.message());
    }
    std::sort(files.begin(), files.end());
    const std::string suffix = ".default";
    for (const std::string &file : files) {
        if (file.size() < 14 || file.substr(file.size() - 14) != ".theme.default") {
            continue;
        }
        std::string own = file.substr(0, file.size() - suffix.size());
        for (const std::string &name : {own, file}) {
            if (std::filesystem::exists(name)) {
                std::string content = readFile(name);
                Properties properties = Properties::parse(isValidUtf8(content) ? content : fromLatin1(content));
                _texts.insert(properties.all().begin(), properties.all().end()); // the first one counts
            }
        }
    }
}

std::string Theme::text(const std::string &key) const {
    auto it = _texts.find(key);
    if (it == _texts.end()) {
        logError("The theme has no text for " + key);
        return "No theme available";
    }
    return it->second;
}

} // namespace drftpd
