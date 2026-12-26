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

#include "pattern.h"
#include "sections.h"
#include "util.h"

#include <functional>
#include <map>
#include <optional>
#include <string>
#include <vector>

/** irc.announce.conf: which channels get which messages. */
namespace drftpd {

class AnnounceConfig {
public:
    struct Route {
        std::vector<std::string> channels;
        std::string section, color, path; // as the message shall name them
    };
    using SectionOf = std::function<std::optional<Section>(const std::string &directory)>;

    /** Entries without one of these channels do not count. */
    AnnounceConfig(const Properties &config, const std::vector<std::string> &channels);

    /** For a message that is not about a path; nothing when no channel wants it. */
    std::optional<Route> route(const std::string &type) const;
    /** For a file, or for a directory. The first entry that fits decides, also when its channel is "null". */
    std::optional<Route> route(const std::string &type, const std::string &path, bool isDirectory,
                               const SectionOf &sectionOf) const;

private:
    struct Entry {
        std::vector<std::string> channels;
        std::string name;               // of the section, or what to call it
        std::optional<Pattern> pattern; // only for paths
        bool isRegex = false;
        size_t start = 0;               // how much of the path the message leaves out when it is not a regex
        std::string shortened(const std::string &path) const;
    };
    struct Entries {
        std::vector<Entry> paths, sections;
        std::optional<Entry> simple;
    };
    Entries read(const Properties &config, const std::string &type, const std::vector<std::string> &channels) const;

    std::map<std::string, Entries> _types;
};

} // namespace drftpd
