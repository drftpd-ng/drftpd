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

namespace drftpd {

/** Tells IRC at the end of a day, week and month who has uploaded and downloaded the most. config/plugins/dailystats.conf */
class DailyStats : public plugin::Plugin {
public:
    explicit DailyStats(Master &master) : _master(master) {}

    void load(Host &host) override;
    void reload() override;

private:
    void announce(TransferCounts::Period period, bool isUpload);

    Master &_master;
    std::mutex _mutex;
    bool _showsIdle = false;
    size_t _count = 5;
    std::vector<std::string> _exemptGroups;
};

} // namespace drftpd
