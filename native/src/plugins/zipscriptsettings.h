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
#pragma once

#include "zipscript.h"

namespace drftpd {

/** One reading of zipscript.conf. */
struct Zipscript::Settings {
    explicit Settings(const Properties &config);

    bool isOn(const char *key) const { return config.isTrue(key, false); }
    /** nocheck.dirs */
    bool isUnchecked(const std::string &directory) const;
    /** Whether the name may come before the .sfv, and without being in it. */
    bool isAllowedWithoutSfv(const std::string &name) const;
    bool needsSfvFirst(const std::string &directory, const User &user, const Accounts &accounts) const;
    /** Whether a directory next to it or its path forbids an .sfv there. */
    bool deniesSfvBesides(const std::string &path) const;
    bool deniesSfvNextTo(const std::string &directoryName) const;
    bool isBanned(const std::string &directory, const std::string &name) const;

    Properties config;
    RaceNames names;

private:
    using Patterns = std::vector<Pattern>;
    /** What is not valid is left out, with a warning. */
    static std::optional<Pattern> glob(const std::string &text, const char *key, bool ignoreCase);
    static Patterns globs(const std::string &text, const char *separators, const char *key, bool ignoreCase);
    static bool matchesAny(const Patterns &patterns, const std::string &text);

    Patterns _unchecked, _sfvFirst, _sfvFirstIgnored, _banned;
    Permission _sfvFirstUsers;
    std::vector<std::string> _extensions; // with the dot
    std::optional<Pattern> _denyingNames, _exemptPaths;
    std::vector<std::pair<Pattern, Patterns>> _bannedIn;
};

} // namespace drftpd
