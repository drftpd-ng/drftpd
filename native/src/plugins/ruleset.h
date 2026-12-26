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

#include "pattern.h"

#include <functional>
#include <map>
#include <optional>
#include <set>
#include <string>
#include <vector>

/** Rules for the names of releases, from the files in config/plugins/rulescheck; example-tv-hd.rules.dist explains them. */
namespace drftpd {

struct RuleLimits {
    int fileKb = 256, rules = 200, regexLength = 300;
};

/** What is wrong with a file, with its name and the line. */
struct RuleFileError : std::runtime_error {
    RuleFileError(const std::string &file, int line, const std::string &problem);
};

/** The parts of the name of a release. */
struct ReleaseName {
    struct Tag {
        std::string text, wordClass; // the class is empty for an unknown word
    };
    std::string name;
    std::optional<std::string> group;
    bool hasAnchor = false; // the year or episode that ends the title, if the rules want one
    std::vector<Tag> tags;
};

class RuleSet {
public:
    enum class Action { Info, Warn };
    struct Outcome {
        enum Status { Passed, Failed, Unknown } status = Passed;
        std::string detail = {};
    };
    using Check = std::function<Outcome(const ReleaseName &)>;
    struct Rule {
        std::string id, type;
        Action action;
        std::string message;
        Check check;
    };
    struct Finding {
        const Rule *rule;
        std::string detail;
    };
    struct Result {
        bool isExempt = false;
        std::vector<Finding> failed, unknown;
    };

    /** Throws RuleFileError. */
    static RuleSet parse(const std::string &file, const std::string &content, const RuleLimits &limits);

    const std::string &name() const { return _name; }
    const std::string &version() const { return _version; }
    const std::vector<Rule> &rules() const { return _rules; }
    /** Throws PatternError when it can not be told. */
    bool isFor(const std::string &directory) const;
    Result check(const std::string &releaseName) const;

private:
    enum class Anchor { Episode, Year, None };
    struct Line {
        std::string value;
        int number = 0;
    };
    struct RawRule {
        int number, line;
        std::map<std::string, Line> fields;
    };
    class Reader;

    ReleaseName read(const std::string &releaseName) const;
    /** The class of the word that starts there, and of how many tokens it is; the longest one counts. */
    std::pair<std::string, size_t> wordAt(const std::vector<std::string> &tokens, size_t start) const;
    size_t findYear(const std::vector<std::string> &tokens) const;
    static std::vector<std::string> tokensOf(const std::string &text);

    std::string _name, _version;
    std::vector<Pattern> _bindings;
    Anchor _anchor = Anchor::None;
    std::set<std::string> _exemptGroups;
    std::set<std::string> _classes;
    std::map<std::string, std::string> _words; // in lower case, to their class
    size_t _maxTokens = 0;                     // of a word
    std::vector<Rule> _rules;
};

const char *nameOf(RuleSet::Action action);

} // namespace drftpd
