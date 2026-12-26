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

/** Who has uploaded enough in a day, week or month, and what happens to the others. config/plugins/trial.conf */
class Trial : public plugin::Plugin {
public:
    explicit Trial(Master &master) : _master(master) {}

    void load(Host &host) override;
    void reload() override;

private:
    struct Rule { // the numbered lines
        bool forGroups; // GroupTop shows groups; what happens at the end is the same as with TopTrial
        std::string name;
        TransferCounts::Period period;
        std::vector<std::string> pass, fail;
        Permission users;
        int list, keep, percent;
        int64_t min; // bytes; negative without one
    };
    struct GroupTotal {
        std::string name;
        int64_t bytes = 0;
        int members = 0;
        int64_t average() const { return bytes / members; }
    };
    static Rule ruleFrom(const Properties &config, const std::string &number);
    std::vector<Rule> rules() const;

    /** Those that take part, the one with the most uploads first. */
    std::vector<User> usersOf(const Rule &rule) const;
    static std::vector<GroupTotal> groupsOf(const Rule &rule, const std::vector<User> &users);
    /** The share of the first one that everybody has to reach. */
    static int64_t share(const Rule &rule, const std::vector<User> &users);
    std::string timeLeft(const Rule &rule) const;

    void end(const Rule &rule);
    void treat(const User &user, const std::vector<std::string> &command);

    Reply show(const std::function<void(const Rule &, Reply &)> &add) const;
    void showUsers(Call &call, const Rule &rule, bool all, Reply &reply) const;
    void showGroups(Call &call, const Rule &rule, bool all, Reply &reply) const;
    void showUser(Call &call, const Rule &rule, Reply &reply) const;
    void showGroup(Call &call, const Rule &rule, Reply &reply) const;

    Master &_master;
    mutable std::mutex _mutex;
    std::vector<Rule> _rules;
};

} // namespace drftpd
