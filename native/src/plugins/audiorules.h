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

#include "util.h"

#include <optional>
#include <string>
#include <utility>
#include <vector>

namespace drftpd {

/** SECTION.audio.* of zipscript.conf: the genres, years and bitrates that a section allows. */
class AudioRules {
public:
    /** Nothing when the section has none. */
    static std::optional<AudioRules> load(const Properties &config, const std::string &section);

    /** What is wrong with a file; empty when it is allowed. Bitrate 0: not known, or variable. */
    std::vector<std::string> problems(const std::string &genre, const std::string &year, int kilobits) const;
    bool deletes() const { return _deletes; }

    /** The directory right below the section that the file is in; empty when it is in the section itself. */
    static std::string releaseOf(const std::string &file, const std::string &section);

private:
    bool _deletes = false;
    std::vector<std::string> _bannedGenres, _allowedGenres; // in lower case
    std::vector<std::pair<int, int>> _years;
    std::vector<int> _bitrates;
};

} // namespace drftpd
