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

#include <condition_variable>
#include <deque>
#include <filesystem>
#include <thread>

namespace drftpd {

/**
 * Keeps directories with links to releases: incomplete ones, those without .nfo, .sfv or sample, the latest ones, and
 * all of them by genre, year, artist or language. config/plugins/links.conf and latestdir.conf
 */
class Links : public plugin::Plugin {
public:
    explicit Links(Master &master) : _releases(master), _master(master) {}
    ~Links() override { unload(); }

    void load(Host &host) override;
    void reload() override;
    void unload() override;

private:
    enum class Type { LatestDir, NfoMissing, NoSample, SfvIncomplete, SfvMissing, ZipIncomplete, Sorted };
    enum class SortBy { Genre, Year, Artist, Language };
    struct Rule { // the numbered lines
        Type type;
        std::string directory; // of the links; "%" for the one that the release is in
        std::string linkName;  // with ${dirname} and ${section}
        std::set<std::string, IgnoreCaseLess> sections; // empty: all
        Pattern excluded, excludedSections;
        std::optional<Pattern> parts; // names of directories that are a part of the release above
        bool deletes, deletesNuked;
        std::optional<Pattern> sample; // NoSample
        SortBy sortBy;                 // Sorted
        std::string unknown;           // the directory for releases without the value
        size_t count;                  // LatestDir

        bool isPart(const std::string &name) const { return parts && parts->find(name); }
    };
    struct Task {
        enum Type { Created, Removed, Renamed, Fix, Reload } type;
        std::string path, oldPath;
    };
    using Rules = std::vector<Rule>;

    static Rule ruleFrom(const Properties &config, const std::string &number);
    static void makeSorted(Rule &rule, const Properties &config, const std::string &number);
    void checkSorted(const Rule &rule, const Rules &others) const;

    void add(Task task);
    void check(const std::string &directory);
    void work();
    void run(const Rules &rules, const Task &task);

    /** Makes or deletes the links of one directory, as it is now. */
    void update(const Rule &rule, const std::string &directory);
    void updateSorted(const Rule &rule, const std::string &directory);
    void addLatest(const Rule &rule, const std::string &directory, int64_t created = 0);
    /** Deletes the links to the directory and to what was below it; the targets. */
    std::set<std::string> removeLinks(const Rule &rule, const std::string &target);
    void removeDangling(const Rule &rule, const std::string &directory);

    /** Nothing when it can not be told now. */
    std::optional<bool> wantsLink(const Rule &rule, const std::string &directory);
    /** The name of the section; nothing when the rule is not for this directory. */
    std::optional<std::string> sectionFor(const Rule &rule, const std::string &directory) const;
    std::string linkPath(const Rule &rule, const std::string &directory, const std::string &section) const;
    static std::string linkDirectory(const Rule &rule, const std::string &directory);
    std::string releaseOf(const Rule &rule, const std::string &directory) const;
    /** The tag, or the languages of the videos; nothing without any audio or video. */
    std::optional<std::vector<std::string>> valuesOf(const Rule &rule, const std::string &release);
    bool makeLink(const std::string &path, const std::string &target);
    std::vector<Entry> linksIn(const std::string &directory) const;
    /** By target, of a rule of the type Sorted. */
    std::multimap<std::string, std::string> &sortedLinks(const Rule &rule);
    void removeSorted(const Rule &rule, const std::string &link);

    Releases _releases;
    Master &_master;

    std::mutex _mutex;
    std::condition_variable _wake;
    std::shared_ptr<const Rules> _rules;
    std::deque<Task> _tasks;
    std::set<std::string> _toCheck; // directories
    bool _stopping = false;
    std::thread _worker;
    // only for the worker
    std::map<std::string, std::multimap<std::string, std::string>> _sortedLinks; // by the directory of the rule
};

/** A name for a directory from the text of a tag; empty when nothing is left of it. */
std::string directoryNameOf(const std::string &text);

} // namespace drftpd
