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

#include "zipscriptsettings.h"

#include <algorithm>

namespace drftpd {

namespace {

std::vector<std::string> itemsOf(const std::string &text, const char *separators) {
    std::vector<std::string> items;
    for (size_t pos = 0; pos <= text.size();) {
        size_t end = std::min(text.find_first_of(separators, pos), text.size());
        if (std::string item = trim(text.substr(pos, end - pos)); !item.empty()) {
            items.push_back(item);
        }
        pos = end + 1;
    }
    return items;
}

constexpr const char *SPACE = " \t\r\n\f";

std::string withSlash(const std::string &directory) {
    return directory.back() == '/' ? directory : directory + "/";
}

std::optional<Pattern> regex(const Properties &config, const char *key) {
    std::string text = config.get(key, ".*");
    try {
        return Pattern(text);
    } catch (const PatternError &e) {
        logWarn(std::string("zipscript.conf: ") + key + " is not valid: " + e.what());
        return std::nullopt;
    }
}

} // namespace

// ---- names in race results ----

RaceNames::RaceNames(const Properties &config)
    : _enabled(config.isTrue("hideuser.enabled", false)), _groups(names(config.get("hideuser.groups", ""))),
      _users(names(config.get("hideuser.users", ""))), _sections(names(config.get("hideuser.sections", ""))) {
    _userPlaceholder = trim(config.get("hideuser.placeholder", ""));
    _userPlaceholder = _userPlaceholder.empty() ? "Anonymous" : _userPlaceholder;
    _groupPlaceholder = trim(config.get("hideuser.group.placeholder", ""));
    _groupPlaceholder = _groupPlaceholder.empty() ? _userPlaceholder : _groupPlaceholder;
}

RaceNames::Names RaceNames::names(const std::string &text) {
    std::vector<std::string> items = itemsOf(text, " \t\r\n\f,");
    return {items.begin(), items.end()};
}

bool RaceNames::isActive(const std::string &section) const {
    return _enabled && (_sections.empty() || _sections.count(section));
}

std::string RaceNames::user(const std::string &user, const std::string &group, const std::string &section) const {
    return isActive(section) && (_users.count(user) || _groups.count(group)) ? _userPlaceholder : user;
}

std::string RaceNames::group(const std::string &group, const std::string &section) const {
    return isActive(section) && _groups.count(group) ? _groupPlaceholder : group;
}

std::string RaceNames::groupOf(const std::string &user, const std::string &group, const std::string &section) const {
    return isActive(section) && !group.empty() && (_groups.count(group) || _users.count(user)) ? _groupPlaceholder
                                                                                               : group;
}

// ---- zipscript.conf ----

Zipscript::Settings::Settings(const Properties &properties) : config(properties), names(properties) {
    _unchecked = globs(config.get("nocheck.dirs", ""), SPACE, "nocheck.dirs", true);
    if (isOn("sfvfirst.required")) {
        _sfvFirst = globs(config.get("sfvfirst.pathcheck", ""), SPACE, "sfvfirst.pathcheck", false);
        _sfvFirstIgnored = globs(config.get("sfvfirst.pathignore", ""), SPACE, "sfvfirst.pathignore", false);
    }
    _sfvFirstUsers = Permission(config.get("sfvfirst.users", ""));
    for (const std::string &extension : itemsOf(config.get("allowedexts", "") + " sfv", SPACE)) {
        _extensions.push_back("." + extension);
    }
    if (isOn("sfvdeny.subdir")) {
        _denyingNames = regex(config, "sfvdeny.subdir.include");
        _exemptPaths = regex(config, "sfvdeny.subdir.exclude");
    }
    _banned = globs(config.get("banned.filenames", ""), ",", "banned.filenames", true);
    for (int i = 1;; i++) {
        std::string key = "banned.filenames.override." + std::to_string(i);
        std::string path = trim(config.get(key + ".path", ""));
        if (path.empty()) {
            break;
        }
        if (std::optional<Pattern> pattern = glob(path, key.c_str(), true)) {
            _bannedIn.emplace_back(*pattern, globs(config.get(key + ".patterns", ""), ",", key.c_str(), true));
        }
    }
}

std::optional<Pattern> Zipscript::Settings::glob(const std::string &text, const char *key, bool ignoreCase) {
    try {
        return Pattern::glob(text, ignoreCase);
    } catch (const PatternError &e) {
        logWarn(std::string("zipscript.conf: ignoring ") + text + " in " + key + ": " + e.what());
        return std::nullopt;
    }
}

Zipscript::Settings::Patterns Zipscript::Settings::globs(const std::string &text, const char *separators,
                                                         const char *key, bool ignoreCase) {
    Patterns patterns;
    for (const std::string &item : itemsOf(text, separators)) {
        if (std::optional<Pattern> pattern = glob(item, key, ignoreCase)) {
            patterns.push_back(*pattern);
        }
    }
    return patterns;
}

bool Zipscript::Settings::matchesAny(const Patterns &patterns, const std::string &text) {
    return std::any_of(patterns.begin(), patterns.end(), [&](const Pattern &p) { return p.matches(text); });
}

bool Zipscript::Settings::isUnchecked(const std::string &directory) const {
    return matchesAny(_unchecked, withSlash(directory));
}

bool Zipscript::Settings::isAllowedWithoutSfv(const std::string &name) const {
    return (isOn("sfvfirst.allownoext") && name.find('.') == std::string::npos)
            || std::any_of(_extensions.begin(), _extensions.end(),
                           [&](const std::string &extension) { return hasExtension(name, extension.c_str()); });
}

bool Zipscript::Settings::needsSfvFirst(const std::string &directory, const User &user,
                                        const Accounts &accounts) const {
    std::string path = withSlash(directory);
    return matchesAny(_sfvFirst, path) && !matchesAny(_sfvFirstIgnored, path)
            && _sfvFirstUsers.allows(&user, accounts);
}

bool Zipscript::Settings::deniesSfvBesides(const std::string &path) const {
    return _denyingNames && !(_exemptPaths && _exemptPaths->matches(path));
}

bool Zipscript::Settings::deniesSfvNextTo(const std::string &directoryName) const {
    return _denyingNames->matches(directoryName);
}

bool Zipscript::Settings::isBanned(const std::string &directory, const std::string &name) const {
    for (const auto &[path, patterns] : _bannedIn) {
        if (path.matches(directory) || path.matches(withSlash(directory))) {
            return matchesAny(patterns, name);
        }
    }
    return matchesAny(_banned, name);
}

} // namespace drftpd
