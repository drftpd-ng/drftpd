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

#include "drftpd/plugin.h"
#include "master.h"

#include <list>

namespace drftpd {

/** Watches for a while who downloads a release after SITE PRE, and tells it on IRC. config/plugins/prebw.conf */
class PreBandwidth : public plugin::Plugin {
public:
    explicit PreBandwidth(Master &master) : _master(master) {}

    void load(Host &host) override;
    void reload() override;

private:
    struct Schedule { // the numbered lines
        std::vector<int> pauses;            // seconds before each measurement
        int64_t aboveBytes = -1, mostBytes = INT64_MAX;
        size_t averaged = SIZE_MAX;         // only the fastest ones make the average
    };
    struct Downloader {
        std::string name, group;
        int files = 0;
        int64_t bytes = 0;
        std::vector<int64_t> speeds;
    };
    struct Watch {
        std::string path;
        Schedule schedule;
        int64_t next = 0;    // time of the next measurement
        int seconds = 0;     // since the start
        std::vector<std::pair<int, int64_t>> speeds; // seconds and bytes per second
        std::vector<Downloader> downloaders;
    };
    void afterPre(const std::string &path);
    void afterDownload(const Call &call);
    void measure();
    /** Bytes per second of what users download now: of this release, or of everything. */
    int64_t speedOf(const std::string &path) const;
    void announce(Watch watch, size_t mostDownloaders) const;

    Master &_master;
    std::mutex _mutex;
    std::set<std::string, IgnoreCaseLess> _sections; // empty: all
    std::optional<Pattern> _excluded;
    bool _countsOnlyRelease = false;
    size_t _mostDownloaders = 0;
    std::vector<Schedule> _schedules;
    std::list<Watch> _watches;
};

} // namespace drftpd
