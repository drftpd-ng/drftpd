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

#include "releases.h"

#include "drftpd/plugin.h"
#include "master.h"

namespace drftpd {

/** Tells IRC when somebody else has uploaded the most of a release. config/plugins/raceleader.conf */
class RaceLeader : public plugin::Plugin {
public:
    explicit RaceLeader(Master &master) : _releases(master), _master(master) {}

    void load(Host &host) override;
    void reload() override;

private:
    struct Race {
        std::string leader;
        int64_t started = 0;
    };
    void afterUpload(const std::string &path, const std::string &user);
    void announce(const std::string &directory, const Racer &leader, const std::string &previous,
                  const ReleaseStatus &status) const;

    Releases _releases;
    Master &_master;
    std::mutex _mutex;
    int64_t _memory = 0, _leastBytes = 0, _leastFilesAhead = 0; // milliseconds, ...
    std::map<std::string, Race> _races; // by directory
};

} // namespace drftpd
