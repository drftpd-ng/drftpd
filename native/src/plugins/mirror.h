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

#include "jobs.h"
#include "pattern.h"

namespace drftpd {

/** Copies what is uploaded to more slaves, and deletes these copies again later. config/plugins/mirror.conf */
class Mirror : public plugin::Plugin {
public:
    Mirror(Master &master, Jobs &jobs) : _master(master), _jobs(jobs) {}

    void load(Host &host) override;
    void reload() override;

private:
    struct Rule { // the numbered lines
        int copies, priority;
        std::vector<Pattern> paths, excludedPaths;
        std::vector<std::string> slaves, excludedSlaves;
        bool isFor(const std::string &path) const;
    };
    struct Settings {
        std::vector<Rule> rules;
        std::vector<Pattern> alwaysMirrored; // SITE UNMIRROR leaves them alone
        int64_t delay;                       // from SITE PRE to the unmirror in milliseconds, 0: never
    };
    std::shared_ptr<const Settings> settings() const;

    void mirror(const std::string &path) const;
    /** Leaves one copy of each file; user is null for all files. */
    void unmirror(const Entry &directory, const User *user) const;
    void unmirrorLater();
    std::optional<Reply> stopJobsOf(Call &call);

    Master &_master;
    Jobs &_jobs;
    mutable std::mutex _mutex;
    std::shared_ptr<const Settings> _settings;
    std::vector<std::pair<int64_t, std::string>> _toUnmirror; // when, which directory
};

} // namespace drftpd
