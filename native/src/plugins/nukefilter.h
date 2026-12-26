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

namespace drftpd {

/** Nukes new directories with forbidden names after a while. config/plugins/nukefilter.conf */
class NukeFilter : public plugin::Plugin {
public:
    explicit NukeFilter(Master &master) : _master(master) {}

    void load(Host &host) override;
    void reload() override;

private:
    struct Element {
        std::string text;
        int multiplier;
    };
    struct RegexElement {
        Pattern pattern;
        int multiplier;
    };
    struct YearRange {
        int first, last, multiplier;
    };
    /** What a name must not have (filtered), and what it must have (enforced). */
    struct Filter {
        int delay; // seconds
        std::vector<Element> filteredTexts, enforcedTexts, filteredGroups, enforcedGroups;
        std::vector<RegexElement> filteredPatterns, enforcedPatterns;
        std::vector<YearRange> filteredYears, enforcedYears;
        int yearMultiplier, groupMultiplier; // of the enforced ones
    };
    struct Settings {
        std::string user;
        std::vector<Pattern> exemptNames;
        std::set<std::string, IgnoreCaseLess> exemptSections;
        std::optional<Filter> global;
        std::map<std::string, Filter, IgnoreCaseLess> sections;
    };
    struct Item {
        std::string path, reason, element;
        std::string announcement; // the key of the text for IRC
        int multiplier;
        int64_t time;
    };
    static Filter filterFrom(const Properties &config, const std::string &prefix);
    static std::vector<Element> elementsFrom(const Properties &config, const std::string &key);
    static std::vector<YearRange> yearsFrom(const Properties &config, const std::string &key);
    /** The scope is part of the reason. */
    static std::optional<Item> check(const Filter &filter, const std::string &scope, const std::string &name);

    void checkNew(Call &call, const Reply &reply);
    void nuke();

    Master &_master;
    std::mutex _mutex;
    std::shared_ptr<const Settings> _settings;
    std::vector<Item> _toNuke;
};

} // namespace drftpd
