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

#include <cstdint>
#include <optional>
#include <string>
#include <vector>

/** The slave part of SITE SPEEDTEST: measures the connection of the slave against servers of speedtest.net. */
namespace drftpd {

struct SpeedTestResult {
    float up = 0; // megabits per second, 0 when it could not be measured
    float down = 0;
    int32_t latency = 0; // milliseconds
    std::optional<std::string> url; // the server with the lowest latency, nothing when none of them answered
};

class SpeedTest {
public:
    explicit SpeedTest(const Properties &p);

    /** Tests against the server with the lowest latency. Never throws: what fails stays 0. */
    SpeedTestResult run(const std::vector<std::string> &servers) const;

    /** The servers closest to this slave, as speedtest.net sends them (JSON); nothing when that fails. */
    static std::optional<std::string> nearestServers(int64_t limit);

private:
    /** What the parallel requests of one round moved, or of several rounds. */
    struct Amount {
        int64_t bytes = 0;
        double seconds = 0;
        float megabits() const { return seconds > 0 ? float(double(bytes) * 8 / seconds / 1e6) : 0; }
    };

    static int32_t latency(const std::string &server);
    float download(const std::string &server) const;
    float upload(const std::string &server) const;

    std::vector<int> _sizes;
    int _sizeLoop, _downThreads, _upThreads, _payloadLoop;
    std::chrono::seconds _downTime, _upTime;
    std::string _payload;
};

} // namespace drftpd
