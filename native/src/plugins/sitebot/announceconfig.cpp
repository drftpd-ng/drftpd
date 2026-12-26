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
#include "announceconfig.h"

#include <algorithm>
#include <set>
#include <sstream>

namespace drftpd {

static std::string nameOf(const std::string &path) {
    return path.substr(path.rfind('/') + 1);
}

static std::string parentOf(const std::string &path) {
    size_t slash = path.rfind('/');
    return slash == 0 || slash == std::string::npos ? "/" : path.substr(0, slash);
}

/** What stands in a destination: channels, "public" for all of them or "null" for none. */
static std::optional<std::vector<std::string>> destinations(const std::string &text,
                                                            const std::vector<std::string> &channels) {
    std::vector<std::string> result;
    std::istringstream words(text);
    for (std::string word; words >> word;) {
        if (equalsIgnoreCase(word, "null")) {
            return result;
        }
        if (equalsIgnoreCase(word, "public")) {
            return channels.empty() ? std::nullopt : std::optional(channels);
        }
        for (const std::string &channel : channels) {
            if (equalsIgnoreCase(word, channel)) {
                result.push_back(channel);
            }
        }
    }
    return result.empty() ? std::nullopt : std::optional(result);
}

AnnounceConfig::AnnounceConfig(const Properties &config, const std::vector<std::string> &channels) {
    std::set<std::string> types{"default"};
    for (const auto &[key, value] : config.all()) { // <type>.destination, <type>.path.N and <type>.section.N
        for (const char *end : {".destination", ".path.1", ".section.1"}) {
            if (key.ends_with(end)) {
                types.insert(key.substr(0, key.size() - std::string(end).size()));
            }
        }
    }
    for (const std::string &type : types) {
        _types[type] = read(config, type, channels);
    }
}

AnnounceConfig::Entries AnnounceConfig::read(const Properties &config, const std::string &type,
                                             const std::vector<std::string> &channels) const {
    Entries entries;
    auto readAll = [&](const std::string &kind, const std::function<void(const std::string &, Entry)> &add) {
        for (int i = 1;; i++) {
            const std::string key = type + "." + kind + "." + std::to_string(i);
            const std::string *value = config.find(key);
            if (!value) {
                return;
            }
            const std::string destination = config.get(key + ".destination", "");
            if (trim(destination).empty()) {
                logError(key + " in irc.announce.conf has no " + key + ".destination");
            } else if (auto to = destinations(destination, channels)) {
                Entry entry;
                entry.channels = *to;
                entry.name = *value;
                add(key, entry);
            }
        }
    };
    readAll("path", [&](const std::string &key, Entry entry) {
        const std::string pattern = entry.name;
        entry.name = config.get(key + ".displayname", "");
        entry.isRegex = config.isTrue(key + ".regex", false);
        entry.start = pattern.rfind('/') == std::string::npos ? 0 : pattern.rfind('/') + 1;
        try {
            entry.pattern = entry.isRegex ? Pattern(pattern, true) : Pattern::glob(pattern);
            entries.paths.push_back(entry);
        } catch (const PatternError &e) {
            logWarn(key + " in irc.announce.conf is wrong: " + e.what());
        }
    });
    readAll("section", [&](const std::string &, Entry entry) { entries.sections.push_back(entry); });
    if (auto to = destinations(config.get(type + ".destination", ""), channels)) {
        Entry simple;
        simple.channels = *to;
        entries.simple = simple;
    }
    return entries;
}

std::optional<AnnounceConfig::Route> AnnounceConfig::route(const std::string &type) const {
    for (const std::string &name : {type, std::string("default")}) {
        if (auto entries = _types.find(name); entries != _types.end() && entries->second.simple) {
            return Route{entries->second.simple->channels, "", "", ""};
        }
    }
    return std::nullopt;
}

/** What a message calls the path when the entry has a displayname. */
std::string AnnounceConfig::Entry::shortened(const std::string &path) const {
    std::string part;
    if (!isRegex) {
        part = path.substr(std::min(start, path.size()));
    } else if (auto groups = pattern->groups(path + "/")) {
        auto group = [&](const char *groupName) {
            size_t index = pattern->groupNamed(groupName);
            return index ? (*groups)[index] : "";
        };
        part = group("announce");
        if (part.empty() && !pattern->groupNamed("announce")) {
            const std::string left = group("truncate");
            part = left.empty() ? path + "/" : path.substr(std::min(left.size(), path.size()));
        }
    } else {
        part = path + "/";
    }
    return trim(part).empty() ? nameOf(path) : part;
}

std::optional<AnnounceConfig::Route> AnnounceConfig::route(const std::string &type, const std::string &path,
                                                           bool isDirectory, const SectionOf &sectionOf) const {
    const std::string directory = isDirectory ? path : parentOf(path);
    const std::optional<Section> section = sectionOf(directory);
    const Entry *found = nullptr;
    const bool isUpload = type == "store"; // only what its paths name, or IRC would hear of each file
    for (const std::string &name : {type, std::string("default")}) {
        auto entries = _types.find(name);
        if (entries == _types.end() || found || (isUpload && name != type)) {
            continue;
        }
        for (const Entry &entry : entries->second.paths) {
            if (!found && (entry.pattern->matches(isDirectory ? path + "/" : path)
                    || (isUpload && entry.pattern->matches(nameOf(path))))) {
                found = &entry;
            }
        }
        for (const Entry &entry : entries->second.sections) {
            if (!found && !isUpload && (entry.name == "*" || (section && equalsIgnoreCase(entry.name, section->name)))) {
                found = &entry;
            }
        }
    }
    if (!found) {
        return std::nullopt;
    }
    Route route;
    route.channels = found->channels;
    route.color = section ? section->color : "15";
    const bool isPlain = found->name.empty() || found->name == "*"; // it does not say what to call the section
    route.section = !isPlain ? found->name
            : parentOf(directory) == "/" || !section || section->current == "/" ? "/" : section->name;
    if (found->pattern && !isPlain) {
        route.path = found->shortened(path);
    } else if (parentOf(path) == "/" || !section || section->path == "/") {
        route.path = path.substr(1);
    } else {
        route.path = path.size() > section->path.size() + 1 ? path.substr(section->path.size() + 1) : nameOf(path);
    }
    return route;
}

} // namespace drftpd
