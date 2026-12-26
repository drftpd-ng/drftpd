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

#include "ruleset.h"

#include "util.h"

#include <algorithm>
#include <ctime>

namespace drftpd {

namespace {

constexpr size_t MAX_TEXT = 512; // that a regular expression looks at
constexpr size_t NOWHERE = std::string::npos;

using Outcome = RuleSet::Outcome;

std::string joined(const std::vector<std::string> &items, const std::string &separator) {
    std::string text;
    for (const std::string &item : items) {
        text += (text.empty() ? "" : separator) + item;
    }
    return text;
}

std::string wordOf(const std::vector<std::string> &tokens, size_t start, size_t count) {
    return joined({tokens.begin() + long(start), tokens.begin() + long(start + count)}, ".");
}

std::vector<uint32_t> charactersOf(const std::string &text) {
    std::vector<uint32_t> characters;
    for (size_t pos = 0; pos < text.size();) {
        characters.push_back(nextCodePoint(text, pos));
    }
    return characters;
}

bool isYear(const std::string &token) {
    static const Pattern year("(?:19|20)\\d\\d");
    if (!year.matches(token)) {
        return false;
    }
    time_t now = time(nullptr);
    tm local{};
    localtime_r(&now, &local);
    return parseLong(token) <= local.tm_year + 1901;
}

bool isDate(const std::vector<std::string> &tokens, size_t i) {
    static const Pattern month("0[1-9]|1[0-2]"), day("0[1-9]|[12]\\d|3[01]");
    return i + 2 < tokens.size() && isYear(tokens[i]) && month.matches(tokens[i + 1]) && day.matches(tokens[i + 2]);
}

Outcome find(const Pattern &pattern, const std::string &text, const std::function<Outcome(bool)> &decide) {
    if (charactersOf(text).size() > MAX_TEXT) {
        return {Outcome::Unknown, "longer than " + std::to_string(MAX_TEXT) + " characters"};
    }
    try {
        return decide(pattern.find(text));
    } catch (const PatternError &) {
        return {Outcome::Unknown, "regular expression too complex"};
    }
}

} // namespace

const char *nameOf(RuleSet::Action action) {
    return action == RuleSet::Action::Warn ? "warn" : "info";
}

RuleFileError::RuleFileError(const std::string &file, int line, const std::string &problem)
    : std::runtime_error(file + (line > 0 ? ":" + std::to_string(line) : "") + ": " + problem) {}

// ---- the files ----

class RuleSet::Reader {
public:
    Reader(const std::string &file, const RuleLimits &limits) : _file(file), _limits(limits) {}

    RuleSet read(const std::string &content);

private:
    using Factory = Check (Reader::*)(const RawRule &);
    struct Type {
        const char *name;
        std::set<std::string> settings;
        Factory make;
    };
    static const std::vector<Type> &types();

    std::vector<std::pair<std::string, Line>> linesOf(const std::string &content) const;
    Rule rule(const RawRule &raw);
    void addWords(const std::string &wordClass, const Line &line);

    Check required(const RawRule &rule);
    Check unique(const RawRule &rule);
    Check order(const RawRule &rule);
    Check unknown(const RawRule &rule);
    Check charset(const RawRule &rule);
    Check length(const RawRule &rule);
    Check group(const RawRule &rule);
    Check regex(const RawRule &rule);

    /** Without an anchor the words after it are not known. */
    Outcome withoutAnchor(Outcome::Status status) const;
    std::vector<std::string> classes(const RawRule &rule) const;
    Line setting(const RawRule &rule, const std::string &key) const;
    static bool has(const RawRule &rule, const std::string &key) { return rule.fields.count(key) != 0; }
    std::string identifier(const std::string &key, const Line *line, int near, const char *pattern) const;
    const Line &filled(const std::string &key, const Line *line, int near = 0) const;
    std::vector<std::string> list(const std::string &key, const Line &line) const;
    int number(const std::string &key, const Line &line) const;
    Pattern pattern(const Line &line, bool isGlob) const;
    size_t option(const std::string &key, const Line &line, const std::vector<std::string> &options) const;
    [[noreturn]] void fail(const Line &line, const std::string &problem) const {
        throw RuleFileError(_file, line.number, problem);
    }

    const std::string _file;
    const RuleLimits _limits;
    RuleSet _set;
};

RuleSet RuleSet::parse(const std::string &file, const std::string &content, const RuleLimits &limits) {
    if (content.size() > size_t(limits.fileKb) * 1024) {
        throw RuleFileError(file, 0, "larger than limits.file.kb=" + std::to_string(limits.fileKb));
    }
    return Reader(file, limits).read(content);
}

const std::vector<RuleSet::Reader::Type> &RuleSet::Reader::types() {
    static const std::vector<Type> types{
            {"name.charset", {"allowed"}, &Reader::charset}, {"name.group", {"pattern"}, &Reader::group},
            {"name.length", {"min", "max"}, &Reader::length}, {"name.order", {"classes"}, &Reader::order},
            {"name.regex", {"pattern", "mode"}, &Reader::regex}, {"name.required", {"classes"}, &Reader::required},
            {"name.unique", {"classes"}, &Reader::unique}, {"name.unknown", {"allow"}, &Reader::unknown}};
    return types;
}

std::vector<std::pair<std::string, RuleSet::Line>> RuleSet::Reader::linesOf(const std::string &content) const {
    if (!isValidUtf8(content)) {
        throw RuleFileError(_file, 0, "not a UTF-8 text file");
    }
    std::vector<std::pair<std::string, Line>> lines;
    std::map<std::string, int> known;
    int number = 0;
    for (size_t pos = content.starts_with("\xEF\xBB\xBF") ? 3 : 0; pos <= content.size();) {
        size_t end = std::min(content.find_first_of("\r\n", pos), content.size());
        std::string line = trim(content.substr(pos, end - pos));
        pos = end + (content.compare(end, 2, "\r\n") == 0 ? 2 : 1);
        number++;
        if (line.empty() || line[0] == '#') {
            continue;
        }
        size_t equals = line.find('=');
        if (equals == NOWHERE || equals == 0) {
            throw RuleFileError(_file, number, "expected key=value");
        }
        std::string key = trim(line.substr(0, equals));
        if (auto [before, isNew] = known.try_emplace(key, number); !isNew) {
            throw RuleFileError(_file, number,
                                "duplicate key '" + key + "' (first on line " + std::to_string(before->second) + ")");
        }
        lines.push_back({key, {trim(line.substr(equals + 1)), number}});
    }
    return lines;
}

RuleSet RuleSet::Reader::read(const std::string &content) {
    static const Pattern numbered("(bind|rule)\\.([1-9]\\d{0,5})(?:\\.(.+))?"), wordClass("[A-Za-z0-9_-]{1,32}");
    const auto lines = linesOf(content);
    const Line *name = nullptr, *version = nullptr;
    std::map<int, Line> bindings;
    std::map<int, RawRule> rules;
    for (const auto &[key, line] : lines) {
        auto parts = numbered.groups(key);
        if (key == "name") {
            name = &line;
        } else if (key == "version") {
            version = &line;
        } else if (key == "exempt.groups") {
            for (const std::string &group : line.value.empty() ? std::vector<std::string>() : list(key, line)) {
                _set._exemptGroups.insert(lowerCase(group));
            }
        } else if (key == "anchor") {
            _set._anchor = Anchor(option(key, line, {"episode", "year", "none"}));
        } else if (key.starts_with("vocab.")) {
            std::string words = key.substr(6);
            if (!wordClass.matches(words)) {
                fail(line, "invalid vocabulary name '" + words + "'");
            }
            addWords(words, line);
        } else if (parts && (*parts)[1] == "bind" && (*parts)[3].empty()) {
            bindings[std::stoi((*parts)[2])] = line;
        } else if (parts && (*parts)[1] == "rule" && !(*parts)[3].empty()) {
            int number = std::stoi((*parts)[2]);
            rules.try_emplace(number, RawRule{number, line.number, {}}).first->second.fields[(*parts)[3]] = line;
        } else {
            fail(line, "unknown key '" + key + "'");
        }
    }
    _set._name = identifier("name", name, 0, "[A-Za-z0-9._-]{1,64}");
    _set._version = identifier("version", version, 0, "[A-Za-z0-9._-]{1,64}");
    if (bindings.empty()) {
        throw RuleFileError(_file, 0, "no binding, add bind.1=/SECTION/*");
    }
    for (const auto &[number, line] : bindings) {
        std::string key = "bind." + std::to_string(number);
        if (filled(key, &line).value[0] != '/') {
            fail(line, key + " must start with '/'");
        }
        _set._bindings.push_back(pattern(line, true));
    }
    if (rules.empty()) {
        throw RuleFileError(_file, 0, "no rules");
    }
    if (rules.size() > size_t(_limits.rules)) {
        throw RuleFileError(_file, 0, std::to_string(rules.size()) + " rules, more than limits.rules="
                + std::to_string(_limits.rules));
    }
    std::set<std::string> ids;
    for (const auto &[number, raw] : rules) {
        _set._rules.push_back(rule(raw));
        if (!ids.insert(lowerCase(_set._rules.back().id)).second) {
            fail(raw.fields.at("id"), "rule id '" + _set._rules.back().id + "' is used twice");
        }
    }
    return std::move(_set);
}

void RuleSet::Reader::addWords(const std::string &wordClass, const Line &line) {
    _set._classes.insert(wordClass);
    const std::string key = "vocab." + wordClass;
    for (const std::string &word : list(key, filled(key, &line))) {
        std::vector<std::string> tokens = tokensOf(word);
        if (tokens.empty()) {
            fail(line, "'" + word + "' has only separators");
        }
        _set._words.emplace(lowerCase(joined(tokens, ".")), wordClass);
        _set._maxTokens = std::max(_set._maxTokens, tokens.size());
    }
}

RuleSet::Rule RuleSet::Reader::rule(const RawRule &raw) {
    const std::string prefix = "rule." + std::to_string(raw.number) + ".";
    auto line = [&](const char *key) { return has(raw, key) ? &raw.fields.at(key) : nullptr; };
    std::string id = identifier(prefix + "id", line("id"), raw.line, "[A-Za-z0-9._-]{1,32}");
    Line check = setting(raw, "check");
    std::vector<std::string> names;
    const Type *type = nullptr;
    for (const Type &t : types()) {
        names.push_back(t.name);
        type = check.value == t.name ? &t : type;
    }
    if (!type) {
        fail(check, "unknown check '" + check.value + "', this version has " + joined(names, ", "));
    }
    for (const auto &[key, field] : raw.fields) {
        if (key != "id" && key != "check" && key != "action" && key != "message" && !type->settings.count(key)) {
            fail(field, "unknown key '" + prefix + key + "' for " + check.value);
        }
    }
    Action action = Action::Info;
    if (const Line *wanted = line("action")) {
        if (wanted->value == "nuke") {
            fail(*wanted, "action 'nuke' is not available in this version, use info or warn");
        }
        action = Action(option(prefix + "action", *wanted, {"info", "warn"}));
    }
    std::string message = has(raw, "message") ? setting(raw, "message").value : check.value;
    return {id, check.value, action, message, (this->*type->make)(raw)};
}

const RuleSet::Line &RuleSet::Reader::filled(const std::string &key, const Line *line, int near) const {
    if (!line) {
        throw RuleFileError(_file, near, key + " is missing");
    }
    if (line->value.empty()) {
        fail(*line, key + " is empty");
    }
    return *line;
}

RuleSet::Line RuleSet::Reader::setting(const RawRule &rule, const std::string &key) const {
    return filled("rule." + std::to_string(rule.number) + "." + key, has(rule, key) ? &rule.fields.at(key) : nullptr,
                  rule.line);
}

std::string RuleSet::Reader::identifier(const std::string &key, const Line *line, int near, const char *allowed) const {
    if (!Pattern(allowed).matches(filled(key, line, near).value)) {
        fail(*line, key + " can only have letters, digits, '.', '_' and '-', and must not be too long");
    }
    return line->value;
}

std::vector<std::string> RuleSet::Reader::list(const std::string &key, const Line &line) const {
    std::vector<std::string> items;
    for (size_t pos = 0; pos <= line.value.size();) {
        size_t end = std::min(line.value.find(',', pos), line.value.size());
        items.push_back(trim(line.value.substr(pos, end - pos)));
        if (items.back().empty()) {
            fail(line, key + " has an empty item");
        }
        pos = end + 1;
    }
    return items;
}

int RuleSet::Reader::number(const std::string &key, const Line &line) const {
    if (!Pattern("\\d{1,6}").matches(line.value)) {
        fail(line, key + " is not a number");
    }
    return std::stoi(line.value);
}

Pattern RuleSet::Reader::pattern(const Line &line, bool isGlob) const {
    if (charactersOf(line.value).size() > size_t(_limits.regexLength)) {
        fail(line, "pattern longer than limits.regex.length=" + std::to_string(_limits.regexLength));
    }
    try {
        return isGlob ? Pattern::glob(line.value) : Pattern(line.value);
    } catch (const PatternError &e) {
        fail(line, e.what());
    }
}

size_t RuleSet::Reader::option(const std::string &key, const Line &line, const std::vector<std::string> &options) const {
    auto found = std::find(options.begin(), options.end(), line.value);
    if (found == options.end()) {
        fail(line, "unknown " + key + " '" + line.value + "', expected " + joined(options, ", "));
    }
    return size_t(found - options.begin());
}

std::vector<std::string> RuleSet::Reader::classes(const RawRule &rule) const {
    Line line = setting(rule, "classes");
    std::vector<std::string> classes = list("classes", line);
    std::set<std::string> known;
    for (const std::string &name : classes) {
        if (!_set._classes.count(name)) {
            fail(line, "there is no vocab." + name);
        }
        if (!known.insert(name).second) {
            fail(line, "'" + name + "' is listed twice");
        }
    }
    return classes;
}

// ---- the checks ----

RuleSet::Outcome RuleSet::Reader::withoutAnchor(Outcome::Status status) const {
    return {status, std::string("no ") + (_set._anchor == Anchor::Year ? "year" : "episode (S01E02, S01, 1x02 or a date)")
            + " in the name"};
}

RuleSet::Check RuleSet::Reader::required(const RawRule &rule) {
    return [classes = classes(rule), none = withoutAnchor(Outcome::Failed)](const ReleaseName &name) -> Outcome {
        if (!name.hasAnchor) {
            return none;
        }
        std::vector<std::string> missing = classes;
        for (const ReleaseName::Tag &tag : name.tags) {
            std::erase(missing, tag.wordClass);
        }
        return missing.empty() ? Outcome{} : Outcome{Outcome::Failed, "missing: " + joined(missing, ", ")};
    };
}

RuleSet::Check RuleSet::Reader::unique(const RawRule &rule) {
    return [classes = classes(rule), none = withoutAnchor(Outcome::Unknown)](const ReleaseName &name) -> Outcome {
        if (!name.hasAnchor) {
            return none;
        }
        std::vector<std::pair<std::string, std::vector<std::string>>> found; // the words of each class
        for (const ReleaseName::Tag &tag : name.tags) {
            if (std::find(classes.begin(), classes.end(), tag.wordClass) == classes.end()) {
                continue;
            }
            auto same = std::find_if(found.begin(), found.end(), [&](const auto &f) { return f.first == tag.wordClass; });
            if (same == found.end()) {
                found.push_back({tag.wordClass, {tag.text}});
            } else {
                same->second.push_back(tag.text);
            }
        }
        std::vector<std::string> repeated;
        for (const auto &[wordClass, words] : found) {
            if (words.size() > 1) {
                repeated.push_back(wordClass + " (" + joined(words, " ") + ")");
            }
        }
        return repeated.empty() ? Outcome{} : Outcome{Outcome::Failed, "more than one " + joined(repeated, ", ")};
    };
}

RuleSet::Check RuleSet::Reader::order(const RawRule &rule) {
    return [classes = classes(rule), none = withoutAnchor(Outcome::Unknown)](const ReleaseName &name) -> Outcome {
        if (!name.hasAnchor) {
            return none;
        }
        const ReleaseName::Tag *last = nullptr;
        auto lastPlace = classes.begin();
        for (const ReleaseName::Tag &tag : name.tags) {
            auto place = std::find(classes.begin(), classes.end(), tag.wordClass);
            if (place == classes.end()) {
                continue;
            }
            if (last && place < lastPlace) {
                return {Outcome::Failed, tag.wordClass + " (" + tag.text + ") must come before " + last->wordClass + " ("
                        + last->text + ")"};
            }
            last = &tag;
            lastPlace = place;
        }
        return {};
    };
}

RuleSet::Check RuleSet::Reader::unknown(const RawRule &rule) {
    std::set<std::string> allowed;
    if (has(rule, "allow")) {
        Line line = setting(rule, "allow");
        for (const std::string &word : list("allow", line)) {
            if (word.find_first_of("._") != NOWHERE) {
                fail(line, "'" + word + "' contains a separator, put it in a vocabulary");
            }
            allowed.insert(lowerCase(word));
        }
    }
    return [allowed, none = withoutAnchor(Outcome::Unknown)](const ReleaseName &name) -> Outcome {
        if (!name.hasAnchor) {
            return none;
        }
        std::vector<std::string> unknown;
        for (const ReleaseName::Tag &tag : name.tags) {
            if (tag.wordClass.empty() && !allowed.count(lowerCase(tag.text))) {
                unknown.push_back(tag.text);
            }
        }
        return unknown.empty() ? Outcome{} : Outcome{Outcome::Failed, "unknown: " + joined(unknown, ", ")};
    };
}

RuleSet::Check RuleSet::Reader::charset(const RawRule &rule) {
    Line line = setting(rule, "allowed");
    std::vector<std::pair<uint32_t, uint32_t>> ranges;
    for (size_t pos = 0; (pos = line.value.find_first_not_of(" \t", pos)) != NOWHERE;) {
        size_t end = std::min(line.value.find_first_of(" \t", pos), line.value.size());
        std::string item = line.value.substr(pos, end - pos);
        std::vector<uint32_t> characters = charactersOf(item);
        if (characters.size() != 1 && !(characters.size() == 3 && characters[1] == '-' && characters[0] <= characters[2])) {
            fail(line, "'" + item + "' is not a character or a range such as A-Z");
        }
        ranges.emplace_back(characters.front(), characters.back());
        pos = end;
    }
    return [ranges](const ReleaseName &name) -> Outcome {
        std::set<uint32_t> bad;
        for (uint32_t c : charactersOf(name.name)) {
            if (std::none_of(ranges.begin(), ranges.end(), [&](auto r) { return c >= r.first && c <= r.second; })) {
                bad.insert(c);
            }
        }
        std::string text;
        for (uint32_t c : bad) {
            text += ' ';
            if (c == ' ') {
                text += "space";
            } else {
                appendUtf8(text, c);
            }
        }
        return bad.empty() ? Outcome{} : Outcome{Outcome::Failed, "not allowed:" + text};
    };
}

RuleSet::Check RuleSet::Reader::length(const RawRule &rule) {
    if (!has(rule, "min") && !has(rule, "max")) {
        throw RuleFileError(_file, rule.line, "name.length needs min or max");
    }
    size_t min = has(rule, "min") ? size_t(number("min", setting(rule, "min"))) : 0;
    size_t max = has(rule, "max") ? size_t(number("max", setting(rule, "max"))) : NOWHERE;
    if (min > max) {
        fail(setting(rule, "min"), "min is greater than max");
    }
    return [min, max](const ReleaseName &name) -> Outcome {
        size_t length = charactersOf(name.name).size();
        if (length < min || length > max) {
            return {Outcome::Failed, std::to_string(length) + " characters, " + (length < min
                    ? "at least " + std::to_string(min) + " expected" : "at most " + std::to_string(max) + " allowed")};
        }
        return {};
    };
}

RuleSet::Check RuleSet::Reader::group(const RawRule &rule) {
    std::optional<Pattern> wanted;
    if (has(rule, "pattern")) {
        wanted = pattern(setting(rule, "pattern"), false);
    }
    return [wanted](const ReleaseName &name) -> Outcome {
        if (!name.group) {
            return {Outcome::Failed, "no -GROUP at the end"};
        }
        return !wanted ? Outcome{} : find(*wanted, *name.group, [&](bool isFound) {
            return isFound ? Outcome{} : Outcome{Outcome::Failed, "group: " + *name.group};
        });
    };
}

RuleSet::Check RuleSet::Reader::regex(const RawRule &rule) {
    bool rejects = has(rule, "mode") && option("mode", setting(rule, "mode"), {"match", "reject"}) == 1;
    return [rejects, wanted = pattern(setting(rule, "pattern"), false)](const ReleaseName &name) -> Outcome {
        return find(wanted, name.name, [&](bool isFound) {
            return isFound != rejects ? Outcome{} : Outcome{Outcome::Failed,
                    rejects ? "matches a rejected pattern" : "does not match the required pattern"};
        });
    };
}

// ---- names ----

bool RuleSet::isFor(const std::string &directory) const {
    std::string path = directory.ends_with("/") ? directory : directory + "/";
    if (charactersOf(path).size() > MAX_TEXT) {
        throw PatternError("longer than " + std::to_string(MAX_TEXT) + " characters");
    }
    return std::any_of(_bindings.begin(), _bindings.end(), [&](const Pattern &p) { return p.matches(path); });
}

RuleSet::Result RuleSet::check(const std::string &releaseName) const {
    ReleaseName name = read(releaseName);
    Result result;
    if (name.group && _exemptGroups.count(lowerCase(*name.group))) {
        result.isExempt = true;
        return result;
    }
    for (const Rule &rule : _rules) {
        Outcome outcome = rule.check(name);
        if (outcome.status != Outcome::Passed) {
            (outcome.status == Outcome::Failed ? result.failed : result.unknown).push_back({&rule, outcome.detail});
        }
    }
    return result;
}

std::vector<std::string> RuleSet::tokensOf(const std::string &text) {
    std::vector<std::string> tokens;
    for (size_t pos = 0; (pos = text.find_first_not_of("._", pos)) != NOWHERE;) {
        size_t end = std::min(text.find_first_of("._", pos), text.size());
        tokens.push_back(text.substr(pos, end - pos));
        pos = end;
    }
    return tokens;
}

std::pair<std::string, size_t> RuleSet::wordAt(const std::vector<std::string> &tokens, size_t start) const {
    for (size_t count = std::min(_maxTokens, tokens.size() - start); count > 0; count--) {
        auto word = _words.find(lowerCase(wordOf(tokens, start, count)));
        if (word != _words.end()) {
            return {word->second, count};
        }
    }
    return {"", 0};
}

ReleaseName RuleSet::read(const std::string &releaseName) const {
    static const Pattern episode("(?i)s\\d{1,4}(?:-?e\\d{1,4})*|s\\d{1,3}d\\d{1,2}|\\d{1,2}x\\d{2,3}");
    ReleaseName name{releaseName, {}, false, {}};
    std::string body = releaseName;
    size_t dash = releaseName.rfind('-');
    if (dash != NOWHERE && dash > 0 && dash + 1 < releaseName.size()
            && releaseName.find_first_of("._", dash) == NOWHERE) {
        // unless the dash is part of a word, such as WEB-DL
        std::vector<std::string> tokens = tokensOf(releaseName);
        bool isWord = false;
        for (size_t count = 1; count <= std::min(_maxTokens, tokens.size()); count++) {
            isWord |= _words.count(lowerCase(wordOf(tokens, tokens.size() - count, count))) != 0;
        }
        if (!isWord) {
            name.group = releaseName.substr(dash + 1);
            body = releaseName.substr(0, dash);
        }
    }
    const std::vector<std::string> tokens = tokensOf(body);
    size_t next = 0; // the first word after the anchor
    if (_anchor == Anchor::None) {
        name.hasAnchor = true;
    } else if (_anchor == Anchor::Year) {
        size_t year = findYear(tokens);
        name.hasAnchor = year != NOWHERE;
        next = year + 1;
    } else {
        for (size_t i = 0; i < tokens.size() && !name.hasAnchor; i++) {
            bool isEpisode = episode.matches(tokens[i]);
            name.hasAnchor = isEpisode || isDate(tokens, i);
            next = i + (isEpisode ? 1 : 3);
        }
    }
    while (name.hasAnchor && next < tokens.size()) {
        auto [wordClass, count] = wordAt(tokens, next);
        count = std::max<size_t>(count, 1);
        name.tags.push_back({wordOf(tokens, next, count), wordClass});
        next += count;
    }
    return name;
}

/** The last one before the first known word, or else one with a known word or nothing after it. */
size_t RuleSet::findYear(const std::vector<std::string> &tokens) const {
    size_t year = NOWHERE;
    for (size_t i = 1; i < tokens.size() && wordAt(tokens, i).second == 0; i++) {
        year = isYear(tokens[i]) ? i : year;
    }
    for (size_t i = tokens.size(); year == NOWHERE && i-- > 1;) {
        if (isYear(tokens[i]) && (i + 1 == tokens.size() || wordAt(tokens, i + 1).second > 0)) {
            year = i;
        }
    }
    return year;
}

} // namespace drftpd
