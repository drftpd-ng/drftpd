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
#include "releases.h"

#include <condition_variable>
#include <thread>

namespace drftpd {

/**
 * Brings releases of some age to other slaves and to other directories, one after the other for each rule.
 * config/plugins/archive.conf
 */
class Archive : public plugin::Plugin {
public:
    Archive(Master &master, Jobs &jobs) : _releases(master), _master(master), _jobs(jobs) {}
    ~Archive() override { unload(); }

    void load(Host &host) override;
    void reload() override;
    void unload() override;

private:
    enum class Type { ConstantMirroring, OffSlavesToMostFree, OffSlavesToSpecific, ToFolder, ToMostFree, ToSpecific };
    struct Rule { // the numbered lines
        Type type;
        std::string typeName;
        std::optional<Section> section;     // a rule of SITE ARCHIVE has none
        int64_t after = 0, ignoreAfter = 0; // milliseconds; ignoreAfter is negative without one
        int repeat = 1;
        Pattern releases;
        std::optional<Pattern> inside; // with scansubdirs: directories whose content is looked at, too
        bool skipsIncomplete = false, skipsNuked = false;
        std::set<std::string> slaves, offSlaves;
        int copies = 0, priority = 3;
        int64_t deadAfter = 0; // ConstantMirroring
        std::string folder, folderType; // where a release is moved to
        Pattern releaseName;            // for ${rls}
    };
    struct Action {
        std::string id;
        std::string number; // of the rule; empty for SITE ARCHIVE
        Rule rule;
        std::string directory = {};
        std::set<int64_t> jobs = {};
        int64_t started = 0;
        std::set<std::string> failed = {};
        int left = 1;
    };
    using ActionPtr = std::shared_ptr<Action>;
    using Names = std::vector<std::string>;

    std::shared_ptr<const Properties> config() const;
    static const std::map<std::string, Type, IgnoreCaseLess> &types();
    Rule ruleFrom(const Properties &config, const std::string &number) const;
    std::set<std::string> slavesFrom(const Properties &config, const std::string &key) const;

    // ---- the worker ----
    void work();
    void startCycle();
    /** Goes on with it; false when it has ended. */
    bool step(Action &action);
    /** False when there is nothing to do. */
    bool begin(Action &action);
    void end(Action &action);
    void announce(const std::string &what, const Action &action, Values values) const; // for IRC

    std::string oldest(const Action &action);
    bool isDue(const Action &action, const Entry &directory);
    /** Whether the slaves have it as the rule wants it; nothing while that can not be told, as slaves are offline. */
    std::optional<bool> isArchived(const Rule &rule, const std::string &directory);
    bool isArchivedFile(const Rule &rule, const Entry &file) const;
    bool isComplete(const std::string &directory);
    std::set<std::string> destinations(const Rule &rule) const;
    void send(Action &action, const std::set<std::string> &destinations);
    /** Throws VfsError. */
    std::string move(const Rule &rule, const std::string &directory);
    static std::string folderIn(const Rule &rule, const std::string &name);
    static std::string fill(std::string text, const Rule &rule, const std::string &name);
    /** The directory that is being archived and is, or is in, or has this one. */
    std::string busyWith(const std::string &directory, const Action *except) const;
    static bool isOfSection(const Section &section, const std::string &directory);

    Reply add(Call &call);
    Reply showQueue(Call &call) const;
    std::optional<Reply> checkDelete(Call &call) const;
    Selection::Filter spaceFilter(const Properties &config, const std::string &number);

    Releases _releases;
    Master &_master;
    Jobs &_jobs;
    mutable std::mutex _mutex;
    std::condition_variable _wake;
    std::shared_ptr<const Properties> _config;
    std::vector<ActionPtr> _actions; // their directory and jobs change under the lock
    int64_t _cycle = 0, _next = 0;   // milliseconds
    size_t _limit = 10;
    int64_t _lastId = 0;
    bool _stopping = false;
    std::thread _worker;
};

} // namespace drftpd
