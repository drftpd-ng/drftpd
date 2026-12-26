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

#include <cstdint>
#include <string>
#include <vector>

/** The machine that this program runs on. */
namespace drftpd {

struct SystemInfo {
    struct Root {
        std::string path;
        int64_t free = -1;
        int64_t total = -1;
        std::string fsKey;
    };
    std::string osName, osVersion, osArch, runtime, version;
    int32_t processors = -1;
    double loadAverage = -1, cpuLoad = -1, processCpuLoad = -1;
    int64_t totalMemory = -1, freeMemory = -1, totalSwap = -1, freeSwap = -1, memoryUsed = -1, uptime = -1;
    std::vector<Root> roots;
};

/** All but the roots and the runtime. What is not known is -1. */
SystemInfo collectSystemInfo();
/** Free and total are -1 when the directory can not be read. */
SystemInfo::Root rootInfo(const std::string &path);
void primeSystemInfo(); // the CPU load is measured since the previous call

} // namespace drftpd
