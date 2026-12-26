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
#include "pattern.h"
#include "releases.h"

namespace drftpd {

/** Minimum and maximum speeds, and what happens to those who are too slow. config/plugins/traffic.conf */
class Traffic : public plugin::Plugin {
public:
    explicit Traffic(Master &master) : _releases(master), _master(master) {}

    void load(Host &host) override;
    void reload() override;

private:
    struct Rule { // the numbered lines
        enum Action { None, Kick, Ban } action;
        std::string name, reason;
        int64_t minSpeed, maxSpeed; // bytes per second; 0: any
        Pattern included, excluded; // of directories
        Permission users;
        bool uploads, downloads;
        int activateAt;    // percent of the release that must be there; 0: always acts
        int64_t banMillis;
        bool kicksAll;
        // type Dual: for users with several transfers of one release, each faster than minSpeed
        bool isDual;
        size_t limit;
        int64_t cooldown, takenCredits; // milliseconds, bytes
        bool isFor(const std::string &directory, const User &user, const Accounts &accounts) const;
    };
    struct Slow { // or too many at once
        std::string user, path, slave;
        bool isUpload;
        int64_t speed, transferred;
    };
    static Rule ruleFrom(const Properties &config, const std::string &number);
    std::vector<Rule> rules() const;

    void setSpeeds(Call &call, bool isUpload) const;
    void afterTransfer(Call &call, Reply &reply, bool isUpload);
    /** False while the release has too few files. */
    bool isActive(const Rule &rule, const std::string &path);
    void act(const Rule &rule, const Slow &transfer, Session &session) const;
    void findDuals();

    Releases _releases;
    Master &_master;
    mutable std::mutex _mutex;
    std::vector<Rule> _rules;
    std::map<std::string, int64_t> _lastActions; // of the Dual rules: until when they rest
};

} // namespace drftpd
