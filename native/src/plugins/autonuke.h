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

#include "releases.h"

#include "master.h"
#include "pattern.h"

#include <chrono>
#include <list>
#include <memory>
#include <set>

namespace drftpd {

/**
 * Nukes releases that stay incomplete, empty or without a file that they need. config/plugins/autonuke.conf
 * A new release is checked once it is old enough, and has some time then until it is nuked.
 */
class AutoNuke : public plugin::Plugin {
public:
    explicit AutoNuke(Master &master) : _releases(master), _master(master) {}

    void load(Host &host) override;
    void reload() override;

private:
    using Names = std::set<std::string, IgnoreCaseLess>;

    /** What a release must not be; the numbered lines of the configuration. */
    struct Rule {
        enum Type { Incomplete, Missing, Empty, Imdb } type;
        Names sections; // empty: all
        std::map<std::string, int, IgnoreCaseLess> dated; // section and how many days back
        std::string dateFormat;
        Pattern subdirectories;
        int64_t minAge, maxAge, delay; // milliseconds
        std::string reason, announcement; // that one can be empty
        int multiplier;
        bool onlyLogs;
        int minPercent;                     // Incomplete
        std::optional<Pattern> missing;     // Missing
        std::string field, operation, value; // Imdb
        std::optional<Pattern> valuePattern;
        bool allowsSearched;
    };
    struct Settings {
        std::string user;
        bool onlyLogs;
        Names excludedSections;
        Pattern excludedDirectories, excludedSubdirectories;
        std::vector<Rule> rules;
    };
    struct Item {
        std::string release, directory; // the same, or a subdirectory of the release
        int64_t time;
        std::string reason;
        int multiplier;
        bool onlyLogs;
    };

    static Rule ruleFrom(const Properties &config, const std::string &number);
    std::shared_ptr<const Settings> settings() const;
    void announce(const Rule &rule, const Entry &release, const Item &item);
    /** By the file_id.diz, or else by the .sfv; nothing without them. Throws when no slave can tell it. */
    std::optional<ReleaseStatus> statusOf(const std::string &directory);

    /** The section, when releases in it are checked. */
    std::optional<Section> sectionOf(const Settings &settings, const std::string &path) const;
    bool isExcluded(const Settings &settings, const Entry &release) const;
    bool isRecentDate(const Rule &rule, int days, const std::string &directory) const;

    /** Whether the directory is as the rule wants it. */
    bool isFine(const Rule &rule, const std::string &directory);
    bool isComplete(const Rule &rule, const std::string &directory);
    bool isFineMovie(const Rule &rule, const std::string &directory) const;
    /** What to do with the release by the rule, whatever its age is. */
    std::optional<Item> violation(const Rule &rule, const Entry &release);
    /** False when it is too early to tell. */
    bool check(const Settings &settings, const std::string &path);

    void scan();
    void nuke();

    void queueNew(Call &call, const Reply &reply);
    Reply showQueue(Call &call);
    Reply removeFromQueue(Call &call);
    Reply scanSections(Call &call);

    Releases _releases;
    Master &_master;
    mutable std::mutex _mutex;
    std::shared_ptr<const Settings> _settings;
    std::list<std::string> _toCheck;
    std::list<Item> _toNuke;
};

} // namespace drftpd
