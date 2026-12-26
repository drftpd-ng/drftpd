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
#include "ruleset.h"

namespace drftpd {

/** Checks the names of new releases against the rules of their section. config/plugins/rulescheck.conf */
class RulesCheck : public plugin::Plugin {
public:
    explicit RulesCheck(Master &master) : _master(master) {}

    void load(Host &host) override;
    void reload() override;

private:
    struct RuleFile {
        std::string name;
        std::shared_ptr<const RuleSet> set; // the last version without a mistake, if there was one
        std::string error;                  // what is wrong with the file now
    };
    struct Settings {
        bool isOn = false;
        int mostAnnounced = 3;
        RuleSet::Action strongest = RuleSet::Action::Warn;
        std::vector<RuleFile> files;
        std::shared_ptr<const RuleSet> find(const std::string &directory) const;
    };
    struct Violation {
        std::string rule, action, message, detail;
        std::string text() const;
    };
    struct Result {
        std::string set, version, name, status;
        std::vector<Violation> violations;
        std::vector<std::string> unknown; // rules that could not be checked
        Json toJson() const;
    };

    std::shared_ptr<const Settings> settings() const;
    RuleFile loadFile(const std::string &name, const RuleLimits &limits, const Settings &before) const;
    bool isRelease(const Entry &entry) const;
    /** Nothing when there are no rules for it. */
    std::optional<Result> check(const std::string &path) const;
    std::optional<Result> checkAndStore(const Entry &release, const std::string &user);

    /** For IRC: what is wrong with a new release. */
    void announce(const std::string &path, const std::string &user, const Result &result) const;
    void checkNew(const std::string &path, Call &call, Reply &reply);
    Reply rules(Call &call);
    Reply status() const;
    Reply checkCommand(Call &call);
    Reply report(const std::string &path, const std::optional<Result> &result) const;

    Master &_master;
    mutable std::mutex _mutex;
    std::shared_ptr<const Settings> _settings = std::make_shared<Settings>();
};

} // namespace drftpd
