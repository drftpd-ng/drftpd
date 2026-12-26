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
#include "jobs.h"
#include "master.h"
#include "releases.h"

namespace drftpd {

/** SITE FIND, SEARCH and DUPE. There is no index: they look at the files that the master has in memory. */
class Find : public plugin::Plugin {
public:
    using Words = std::vector<std::string>;
    /** An option or an action is used in a wrong way; the text is for the user. */
    struct BadArgument : std::runtime_error {
        using std::runtime_error::runtime_error;
    };

    /** What is looked for, and what to do with it. */
    struct Query {
        std::string start = "/"; // what is below it
        std::optional<Entry::Type> type;
        std::optional<std::string> name; // when only this one matches, to be quick
        std::vector<std::function<bool(const Entry &)>> conditions;

        enum Order { Ascending, Descending, Random } order = Ascending;
        std::string sortField = {}; // in lower case; the path when it is empty
        int limit = 0, mostResults = 0;
        bool isQuiet = false;
        std::string filesOnly = {}; // the option that has only files as result
        enum Dupes { None, KeepOldest, KeepNewest } dupes = None;
    };
    struct Option {
        std::string help;
        bool needsArgument = true;
        std::function<void(Query &, const Words &)> use; // the words of its argument; throws BadArgument
    };
    using Options = std::map<std::string, Option, IgnoreCaseLess>;

    /** Without jobs, files can not be sent to slaves. */
    Find(Master &master, Jobs *jobs) : _releases(master), _master(master), _jobs(jobs) {}

    void load(Host &host) override;

    /** From other plugins, before the master starts. */
    void add(const std::string &name, Option option) { _options[name] = std::move(option); }
    /** Prints a text about each directory. */
    void addText(const std::string &name, std::function<std::string(const Entry &)> textOf);
    /** Files and directories, not links. */
    std::vector<Entry> search(const Query &query) const;

    // For options:
    /** Whether the text has all the words, which may have * and ?, without regard to case. */
    static std::function<bool(const std::string &)> wordsIn(const std::string &text);
    using Range = std::pair<int64_t, int64_t>;
    /** <from>:<to>, either may be missing, or one number. */
    static Range rangeOf(const std::string &text, const std::function<int64_t(const std::string &)> &parse,
                         int64_t least);
    static Range numbersOf(const std::string &text);

private:
    /** Does something with a file or directory; the text for the user is empty when there is none. */
    struct Outcome {
        std::string text;
        bool failed = false;
    };
    struct Action {
        std::string name;
        bool forFiles, forDirectories;
        std::function<Outcome(Call &, const Entry &)> run;
    };
    struct ActionType {
        bool forFiles, forDirectories;
        std::string permission; // unless the configuration has one
        std::function<std::function<Outcome(Call &, const Entry &)>(const Words &)> make; // throws BadArgument
    };

    // A release that is there more than once
    struct Copy {
        std::string path, name;
        int64_t created, changed; // changed: with all that is in it; TOO_LARGE when it is too much to look at
    };
    struct Group {
        std::vector<Copy> copies; // the oldest first
        size_t kept;
    };

    void addOptions();
    void addAudioOptions(Audio kind, const std::string &prefix);
    void addActions();

    Reply find(Call &call);
    Reply quickSearch(Call &call) const;
    std::set<std::string> slavesFrom(const Words &names) const;
    static bool mayUse(const Call &call, const std::string &action, const std::string &fallback);
    /** Whether the user may see it. */
    bool isVisible(const Call &call, const User &user, const Entry &entry) const;
    static void sort(const Query &query, std::vector<Entry> &entries);

    Reply findDupes(Call &call, const Query &query, const std::vector<Action> &actions,
                    const std::vector<Entry> &entries);
    std::vector<Entry> releasesOf(const std::vector<Entry> &directories) const;
    std::vector<Group> groupsOf(const std::vector<Entry> &releases, const Query &query,
                                const std::optional<Pattern> &exclude) const;
    /** Nothing when it is gone. */
    std::optional<int64_t> lastChange(const std::string &path) const;

    Releases _releases;
    Master &_master;
    Jobs *_jobs;
    Options _options; // without the "-"
    std::map<std::string, ActionType, IgnoreCaseLess> _actions;
};

} // namespace drftpd
