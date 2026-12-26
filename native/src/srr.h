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

/** What an SRR file needs of a release: RAR headers, small files, and the structure of video samples (SRS). */
namespace drftpd {

struct RarHeaders {
    enum Status { Ok, Rar5, NotRar } status = Ok;
    std::string name;
    int64_t size = 0;
    std::string blocks; // what follows the block of this volume in an SRR file
    bool recoveryRemoved = false;
};

/** Reads the block headers of a RAR 1.5 - 4.x volume, not the packed data. Throws for a damaged volume. */
RarHeaders readRarHeaders(const std::string &file);

struct SampleResult {
    enum Status {
        Ok,
        NoData, // not a sample that can be used; asking again gives the same answer
        Busy    // another sample is being read, or this one changed meanwhile: ask again later
    } status = Ok;
    std::string reason;
    std::string srs; // the content of the SRS file
};

struct SampleLimits {
    int64_t bytesPerSecond = 16 << 20; // so that the transfers keep the disk
    int seconds = 45;
};

/** Reads one sample at a time, from start to end. Throws when the file is missing or can't be read. */
SampleResult readSample(const std::string &file, int64_t maxBytes, const SampleLimits &limits = {});

} // namespace drftpd
