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

#include "audiorules.h"

#include <algorithm>

namespace drftpd {

namespace {

std::vector<std::string> itemsOf(const std::string &list) {
    std::vector<std::string> items;
    for (const std::string &part : split(list, ',')) {
        if (std::string item = trim(part); !item.empty()) {
            items.push_back(lowerCase(item));
        }
    }
    return items;
}

std::optional<int> numberOf(const std::string &text) {
    try {
        int64_t number = parseLong(trim(text));
        return number >= 0 && number < 1000000 ? std::optional(int(number)) : std::nullopt;
    } catch (const std::invalid_argument &) {
        return std::nullopt;
    }
}

bool contains(const auto &list, const auto &item) {
    return std::find(list.begin(), list.end(), item) != list.end();
}

} // namespace

std::optional<AudioRules> AudioRules::load(const Properties &config, const std::string &section) {
    std::string prefix = section + ".audio.";
    if (!config.find(prefix + "enabled")) {
        prefix = lowerCase(section) + ".audio.";
    }
    if (section.empty() || !config.isTrue(prefix + "enabled", false)) {
        return std::nullopt;
    }
    auto list = [&](const char *key) { return itemsOf(config.get(prefix + key, "")); };
    AudioRules rules;
    rules._deletes = equalsIgnoreCase(trim(config.get(prefix + "action", "warn")), "delete");
    rules._bannedGenres = list("banned.genres");
    rules._allowedGenres = list("allowed.genres");
    for (const std::string &range : list("allowed.years")) {
        size_t dash = range.find('-');
        std::optional<int> from = numberOf(range.substr(0, dash));
        std::optional<int> to = dash == std::string::npos ? from : numberOf(range.substr(dash + 1));
        if (from && to) {
            rules._years.push_back(std::minmax(*from, *to));
        } else {
            logWarn("zipscript.conf: " + prefix + "allowed.years has " + range + ", which is not a year");
        }
    }
    for (const std::string &bitrate : list("allowed.bitrates")) {
        if (std::optional<int> number = numberOf(bitrate)) {
            rules._bitrates.push_back(*number);
        } else {
            logWarn("zipscript.conf: " + prefix + "allowed.bitrates has " + bitrate + ", which is not a number");
        }
    }
    return rules;
}

std::vector<std::string> AudioRules::problems(const std::string &genre, const std::string &year, int kilobits) const {
    std::vector<std::string> problems;
    std::string name = trim(genre), key = lowerCase(name);
    if (!name.empty() && contains(_bannedGenres, key)) {
        problems.push_back("genre '" + name + "' is banned");
    }
    if (!_allowedGenres.empty() && !contains(_allowedGenres, key)) {
        problems.push_back("genre '" + (name.empty() ? "unknown" : name) + "' is not allowed");
    }
    if (!_years.empty()) {
        std::optional<int> number = numberOf(trim(year).substr(0, 4)); // also of 1999-12-31
        bool isAllowed = number && std::any_of(_years.begin(), _years.end(), [&](const auto &range) {
            return *number >= range.first && *number <= range.second;
        });
        if (!isAllowed) {
            problems.push_back("year '" + (number ? std::to_string(*number) : "unknown") + "' is not allowed");
        }
    }
    if (!_bitrates.empty() && kilobits > 0 && !contains(_bitrates, kilobits)) {
        problems.push_back("CBR bitrate " + std::to_string(kilobits) + " kbit/s is not allowed");
    }
    return problems;
}

std::string AudioRules::releaseOf(const std::string &file, const std::string &section) {
    std::string root = section.back() == '/' ? section : section + "/";
    size_t slash = file.find('/', root.size());
    return file.rfind(root, 0) == 0 && slash != std::string::npos ? file.substr(0, slash) : "";
}

} // namespace drftpd
