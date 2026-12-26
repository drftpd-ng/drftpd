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

#include "vfs.h"

#include <map>
#include <mutex>
#include <optional>
#include <vector>

/** Nuked releases: renamed to [NUKED]-..., and their uploaders lose credits. */
namespace drftpd {

class Master;

struct NukeError : std::runtime_error {
    using std::runtime_error::runtime_error;
};

struct Nuke {
    std::string user, path, reason; // path: without the prefix
    std::map<std::string, int64_t> bytes; // of each uploader
    int multiplier = 0;
    int64_t amount = 0, size = 0, time = 0; // amount: the credits that were taken in all

    static Nuke fromJson(const Json &json);
    Json toJson() const;
};

class Nukes {
public:
    static const std::string PREFIX;

    /** With the log of the last 200 nukes in userdata/nukebeans.json. */
    Nukes(Master &master, const std::string &userdata);

    /** Both throw NukeError. The user is the one who nukes. */
    Nuke nuke(const std::string &directory, int multiplier, const std::string &reason, const std::string &user);
    Nuke unnuke(const std::string &directory, const std::string &reason, const std::string &user);

    /** From the log, by the path without the prefix. */
    std::optional<Nuke> find(const std::string &path) const;
    std::vector<Nuke> all() const;
    bool forget(const std::string &path);
    /** Forgets nukes whose directory is gone; how many. */
    int clean();

    /** What the uploader loses. */
    static int64_t amount(int64_t bytes, double ratio, int multiplier);
    /** The path of the nuked directory, or the other way round. */
    static std::string withPrefix(const std::string &path);
    static std::string withoutPrefix(const std::string &path);

    /** For the listing of a nuked directory. */
    std::optional<Entry> reasonEntry(const std::string &directory) const;

    /** SITE APPROVE: a release that is not nuked by the master itself. */
    bool isApproved(const std::string &directory) const;
    void setApproved(const std::string &directory, bool approved);

private:
    void save();
    void announce(const std::string &type, const Nuke &nuke, const std::string &user) const;

    Master &_master;
    const std::string _file;
    std::mutex _nuking; // one at a time
    mutable std::mutex _mutex;
    std::vector<Nuke> _nukes; // the oldest first
};

} // namespace drftpd
