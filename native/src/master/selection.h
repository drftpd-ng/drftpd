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

#include "slaves.h"

#include <functional>
#include <map>
#include <memory>
#include <string>
#include <vector>

/** Chooses the slave for a transfer with the filters of slaveselection-*.conf. */
namespace drftpd {

/** One slave with what the filters look at. The highest score wins. */
struct Candidate {
    std::string name;
    SlaveStatus status;
    int64_t lastTransfer = 0; // in this direction
    int64_t receivedInMonth = 0, sentInMonth = 0;
    int filesInDirectory = 0, filesInRelease = 0;
    int64_t score = 0;
};

struct SelectionRequest {
    Direction direction;
    std::string path;
};

class Selection {
public:
    using Filter = std::function<void(std::vector<Candidate> &, const SelectionRequest &)>;
    /** Makes the filter that has this number in the file. */
    using Factory = std::function<Filter(const Properties &p, const std::string &number)>;
    using Factories = std::map<std::string, Factory, IgnoreCaseLess>;

    static const Factories &builtIn();
    /** Tells it once when a slave comes near its limit for the month, and once when it reaches it. */
    using QuotaListener = std::function<void(const std::string &slave, bool isReached, const std::string &message)>;
    static Factory monthlyTraffic(QuotaListener listener);
    /** Throws std::runtime_error when the file has an error. */
    Selection(const Properties &p, const Factories &factories);

    /** The index of the best one, or -1 when the filters left none. */
    int best(const std::vector<Candidate> &candidates, const SelectionRequest &request) const;
    /** Also remembers that the slave was used. Null when there is none. */
    SlavePtr choose(const std::vector<SlavePtr> &slaves, const SelectionRequest &request, Vfs &vfs) const;
    /** What the filters leave of the slaves, with the scores: for SITE SLAVESELECT. */
    std::vector<Candidate> rate(const std::vector<SlavePtr> &slaves, const SelectionRequest &request, Vfs &vfs) const;

private:
    std::vector<Filter> _filters;
    mutable std::mutex _mutex; // so that two transfers do not both see the same slave as the least used one
    mutable int64_t _lastTime = 0;
};

/** "*5", "/2", "*2/3" or "remove", which is 0. */
double parseMultiplier(const std::string &text);

} // namespace drftpd
