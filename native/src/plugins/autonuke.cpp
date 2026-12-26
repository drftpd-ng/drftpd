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
#include "autonuke.h"

#include <algorithm>

namespace drftpd {

static const std::string IMDB_CLASS = "org.drftpd.imdb.common.IMDBInfo";

// ---- the configuration ----

void AutoNuke::load(Host &host) {
    reload();
    Commands &commands = _master.commands;
    commands.after("MKD", 10, [this](Call &call, Reply &reply) { queueNew(call, reply); });
    commands.add("AutoNukeCommands.doSITE_AUTONUKES", [this](Call &call) { return showQueue(call); });
    commands.add("AutoNukeCommands.doSITE_DELQUEUE", [this](Call &call) { return removeFromQueue(call); });
    commands.add("AutoNukeCommands.doSITE_AUTONUKESCAN", [this](Call &call) { return scanSections(call); });
    std::chrono::seconds interval(parseLong(Properties::loadConfig("plugins/autonuke.conf").get("interval", "60")));
    host.every(interval, [this] {
        scan();
        nuke();
    });
}

void AutoNuke::reload() {
    Properties config = Properties::loadConfig("plugins/autonuke.conf");
    std::vector<Rule> rules;
    for (int i = 1; config.find(std::to_string(i) + ".type"); i++) {
        try {
            rules.push_back(ruleFrom(config, std::to_string(i) + "."));
        } catch (const std::exception &e) {
            throw std::runtime_error("Number " + std::to_string(i) + " in autonuke.conf: " + e.what());
        }
    }
    Names excluded;
    for (const std::string &name : split(config.get("exclude.sections", ""), ',')) {
        excluded.insert(trim(name));
    }
    auto settings = std::make_shared<const Settings>(Settings{trim(config.get("user", "drftpd")),
            config.isTrue("debug", true), excluded, Pattern(config.get("exclude.dirs", "")),
            Pattern(config.get("exclude.subdirs", "")), std::move(rules)});
    std::lock_guard lock(_mutex);
    _settings = settings;
}

AutoNuke::Rule AutoNuke::ruleFrom(const Properties &config, const std::string &number) {
    auto text = [&](const char *key, const char *fallback) { return config.get(number + key, fallback); };
    auto minutes = [&](const char *key, const char *fallback) { return parseLong(trim(text(key, fallback))) * 60000; };
    auto integer = [&](const char *key, const char *fallback) {
        int64_t value = parseLong(trim(text(key, fallback)));
        if (value < 0 || value > INT32_MAX) {
            throw std::runtime_error(std::string(key) + " is out of range");
        }
        return int(value);
    };
    const std::map<std::string, Rule::Type, IgnoreCaseLess> types{{"Incomplete", Rule::Incomplete},
            {"Missing", Rule::Missing}, {"Empty", Rule::Empty}, {"IMDB", Rule::Imdb}};
    auto type = types.find(trim(config.require(number + "type")));
    if (type == types.end()) {
        throw std::runtime_error("there is no type " + config.require(number + "type"));
    }
    Rule rule{type->second, {}, {}, text("dated.format", "MMdd"), Pattern(text("subdirs", "")),
              minutes("minage", "120"), minutes("maxage", "20160"), minutes("nuke.delay", "720"),
              text("nuke.reason", "autonuke"), text("irc", ""), integer("nuke.mult", "1"), config.isTrue(number + "debug", false),
              integer("min.percent", "0"), {}, text("imdb.field", ""), trim(text("imdb.operator", "")),
              text("imdb.value", ""), {}, config.isTrue(number + "imdb.search", false)};
    DatePattern(rule.dateFormat, false); // throws when it is not valid
    if (std::string sections = trim(text("section", "*")); sections != "*") {
        for (const std::string &name : split(sections, ',')) {
            rule.sections.insert(trim(name));
        }
    }
    if (std::string dated = trim(text("dated", "")); !dated.empty()) {
        for (const std::string &item : split(dated, ',')) {
            size_t colon = item.find(':');
            if (colon == std::string::npos) {
                throw std::runtime_error("dated must be <section>:<days back>");
            }
            rule.dated[trim(item.substr(0, colon))] = int(parseLong(trim(item.substr(colon + 1))));
        }
    }
    if (rule.type == Rule::Missing) {
        rule.missing.emplace(config.require(number + "missing"));
    }
    if (rule.type == Rule::Imdb) {
        rule.valuePattern.emplace(rule.value);
    }
    return rule;
}

std::shared_ptr<const AutoNuke::Settings> AutoNuke::settings() const {
    std::lock_guard lock(_mutex);
    return _settings;
}

// ---- which directories are checked ----

std::optional<Section> AutoNuke::sectionOf(const Settings &settings, const std::string &path) const {
    std::optional<Section> section = _master.sections()->of(path);
    return section && !settings.excludedSections.count(section->name) ? section : std::nullopt;
}

bool AutoNuke::isExcluded(const Settings &settings, const Entry &release) const {
    if (settings.excludedDirectories.matches(release.name)) {
        return true;
    }
    std::vector<Entry> content = _master.vfs.list(release.path);
    return std::any_of(content.begin(), content.end(), [&](const Entry &e) {
        return e.isDirectory() && settings.excludedSubdirectories.matches(e.name);
    });
}

void AutoNuke::queueNew(Call &call, const Reply &reply) {
    if (reply.code != 257) {
        return;
    }
    auto settings = this->settings();
    Entry release = _master.vfs.get(_master.files.place(call.session.directory(), call.argument));
    std::optional<Section> section = sectionOf(*settings, release.path);
    if (!section) {
        return;
    }
    std::string above = parentOf(release.path);
    if ((section->isDated ? parentOf(above) : above) != section->path || above == release.path
            || isExcluded(*settings, release)) {
        return;
    }
    std::lock_guard lock(_mutex);
    _toCheck.push_back(release.path);
}

bool AutoNuke::isRecentDate(const Rule &rule, int days, const std::string &directory) const {
    DatePattern pattern(rule.dateFormat, false);
    time_t now = time(nullptr);
    for (int i = 0; i < days; i++) {
        time_t day = now - time_t(i) * 24 * 60 * 60;
        tm local{};
        localtime_r(&day, &local);
        if (pattern.format(local) == directory) {
            return true;
        }
    }
    return false;
}

// ---- the checks ----

bool AutoNuke::isFine(const Rule &rule, const std::string &directory) {
    switch (rule.type) {
    case Rule::Incomplete:
        return isComplete(rule, directory);
    case Rule::Missing: {
        std::vector<Entry> content = _master.vfs.list(directory);
        return std::any_of(content.begin(), content.end(), [&](const Entry &e) {
            return (e.isFile() || e.isDirectory()) && rule.missing->matches(e.name);
        });
    }
    case Rule::Empty: {
        bool hasFile = false;
        _master.files.walk(_master.vfs.get(directory), [&](const Entry &e) { hasFile |= e.isFile(); });
        return hasFile;
    }
    case Rule::Imdb:
        return isFineMovie(rule, directory);
    }
    return true;
}

bool AutoNuke::isComplete(const Rule &rule, const std::string &directory) {
    auto judge = [&](const ReleaseStatus &status) {
        int percent = percentOf(status.present, status.total);
        return status.missing() == 0 || (rule.minPercent > 0 && percent > rule.minPercent);
    };
    try {
        std::optional<ReleaseStatus> status = statusOf(directory);
        return !status || judge(*status);
    } catch (const SlaveUnavailable &) {
        return true; // what no slave can tell now is no reason to nuke
    }
}

std::optional<ReleaseStatus> AutoNuke::statusOf(const std::string &directory) {
    try {
        if (std::optional<Diz> diz = _releases.diz(directory)) {
            if (ReleaseStatus status = _releases.status(*diz, directory); status.total > 0) {
                return status;
            }
        }
    } catch (const SlaveFailure &e) {
        logDebug(directory + ": " + e.what());
    }
    try {
        if (std::optional<Sfv> sfv = _releases.sfv(directory)) {
            if (ReleaseStatus status = _releases.status(*sfv, directory); status.total > 0) {
                return status;
            }
        }
    } catch (const SlaveFailure &e) {
        logDebug(directory + ": " + e.what());
    }
    return std::nullopt;
}

bool AutoNuke::isFineMovie(const Rule &rule, const std::string &directory) const {
    std::optional<Json> movie = _master.vfs.metadata(directory, IMDB_CLASS, "imdb");
    if (!movie || (!rule.allowsSearched && movie->string("_source") == "search")) {
        return true;
    }
    static const std::map<std::string, std::string, IgnoreCaseLess> texts{{"Title", "_title"},
            {"Language", "_language"}, {"Country", "_country"}, {"Director", "_director"}, {"Genres", "_genres"},
            {"Plot", "_plot"}},
            numbers{{"Year", "_year"}, {"Rating", "_rating"}, {"Votes", "_votes"}, {"Runtime", "_runtime"}};
    if (auto key = texts.find(rule.field); key != texts.end()) {
        return (rule.operation == "!") == rule.valuePattern->matches(movie->string(key->second));
    }
    auto key = numbers.find(rule.field);
    if (key == numbers.end() || movie->at(key->second).isNull()) {
        return true;
    }
    int64_t number = movie->at(key->second).number(), limit = 0;
    for (char c : rule.value) {
        limit = c >= '0' && c <= '9' ? std::min<int64_t>(limit * 10 + (c - '0'), INT32_MAX) : limit;
    }
    return !(rule.operation == "<" ? number < limit : rule.operation == ">" ? number > limit
            : rule.operation == "=" ? number == limit : rule.operation == "!=" && number != limit);
}

std::optional<AutoNuke::Item> AutoNuke::violation(const Rule &rule, const Entry &release) {
    std::optional<Entry> bad;
    if (!isFine(rule, release.path)) {
        bad = release;
    } else {
        for (const Entry &e : _master.vfs.list(release.path)) {
            if (e.isDirectory() && rule.subdirectories.matches(e.name) && !isFine(rule, e.path)) {
                bad = e;
                break;
            }
        }
    }
    return bad ? std::optional(Item{release.path, bad->path, bad->lastModified + rule.delay, rule.reason,
                                    rule.multiplier, rule.onlyLogs})
               : std::nullopt;
}

bool AutoNuke::check(const Settings &settings, const std::string &path) {
    std::optional<Section> section = sectionOf(settings, path);
    if (!section) {
        return true;
    }
    Entry release = _master.vfs.get(path);
    int64_t age = nowMillis() - release.lastModified;
    bool isDecided = true;
    for (const Rule &rule : settings.rules) {
        if ((!rule.sections.empty() && !rule.sections.count(section->name)) || age > rule.maxAge) {
            continue;
        }
        auto days = rule.dated.find(section->name);
        if (section->isDated && days != rule.dated.end() && days->second > 0
                && !isRecentDate(rule, days->second, nameOf(parentOf(path)))) {
            continue;
        }
        if (age <= rule.minAge) {
            isDecided = false;
            continue;
        }
        if (std::optional<Item> item = violation(rule, release)) {
            std::lock_guard lock(_mutex);
            if (std::none_of(_toNuke.begin(), _toNuke.end(), [&](const Item &i) { return i.release == path; })) {
                logDebug(path + " will be nuked in " + formatDuration(std::max<int64_t>(0, item->time - nowMillis()))
                         + ": " + item->reason);
                if (item->time > nowMillis()) { // or else it is nuked at once
                    announce(rule, release, *item);
                }
                _toNuke.push_back(std::move(*item));
            }
            return true;
        }
    }
    return isDecided;
}

void AutoNuke::announce(const Rule &rule, const Entry &release, const Item &item) {
    if (rule.announcement.empty() || !_master.isAnnouncing()) {
        return;
    }
    Values values{{"dir", release.name}, {"path", release.path}, {"user", release.user}, {"group", release.group},
            {"dirsize", formatBytes(release.size)}, {"timeleft", formatDuration(item.time - nowMillis())}};
    try {
        std::optional<ReleaseStatus> status = rule.type == Rule::Incomplete ? statusOf(item.directory) : std::nullopt;
        if (status) {
            values.insert({{"var1", std::to_string(status->missing())},
                    {"var2", std::to_string(percentOf(status->missing(), status->total))},
                    {"var3", std::to_string(status->present)}, {"var4", std::to_string(status->total)},
                    {"var5", std::to_string(percentOf(status->present, status->total))}});
        }
    } catch (const std::runtime_error &e) {
        logDebug(item.directory + ": " + e.what());
    }
    _master.announce("autonuke", release.path, [values, text = rule.announcement](Announcer &to) {
        to.say(to.fill(text, values));
    });
}

// ---- once a minute ----

void AutoNuke::scan() {
    auto settings = this->settings();
    std::list<std::string> paths;
    {
        std::lock_guard lock(_mutex);
        paths.swap(_toCheck);
    }
    paths.remove_if([&](const std::string &path) {
        try {
            return _master.nukes.isApproved(path) || check(*settings, path);
        } catch (const VfsError &) {
            return true; // it is gone
        } catch (const std::exception &e) {
            logError("Autonuke can not check " + path + ": " + e.what());
            return true;
        }
    });
    std::lock_guard lock(_mutex);
    _toCheck.splice(_toCheck.begin(), paths);
}

void AutoNuke::nuke() {
    auto settings = this->settings();
    std::vector<Item> due;
    {
        std::lock_guard lock(_mutex);
        for (auto it = _toNuke.begin(); it != _toNuke.end();) {
            if (it->time <= nowMillis()) {
                due.push_back(std::move(*it));
                it = _toNuke.erase(it);
            } else {
                ++it;
            }
        }
    }
    for (const Item &item : due) {
        try {
            Entry release = _master.vfs.get(item.release);
            std::optional<Item> found;
            for (const Rule &rule : settings->rules) {
                found = found ? found : violation(rule, release);
            }
            if (!found || _master.nukes.isApproved(release.path)) {
                logInfo("Autonuke leaves " + release.path + " alone, it is good or approved now");
            } else if (settings->onlyLogs || found->onlyLogs) {
                logInfo("Autonuke would nuke " + release.path + " " + std::to_string(found->multiplier) + "X: "
                        + found->reason);
            } else if (!_master.accounts.user(settings->user)) {
                logError("Autonuke can not nuke, there is no user " + settings->user);
            } else {
                _master.nukes.nuke(release.path, found->multiplier, found->reason, settings->user);
                logInfo("Autonuke nuked " + release.path + " " + std::to_string(found->multiplier) + "X: "
                        + found->reason);
            }
        } catch (const VfsError &) { // it is gone
        } catch (const std::exception &e) {
            logError("Autonuke failed with " + item.release + ": " + e.what());
        }
    }
}

// ---- the commands ----

Reply AutoNuke::showQueue(Call &call) {
    std::optional<Section> wanted = _master.sections()->named(call.argument, _master.vfs);
    if (!call.argument.empty() && !wanted) {
        return {501, "Invalid section!"};
    }
    std::list<Item> items;
    {
        std::lock_guard lock(_mutex);
        _toNuke.remove_if([&](const Item &item) { return !_master.vfs.find(item.directory); });
        items = _toNuke;
    }
    Reply reply = replies::ok();
    reply.add(call.session.text("autonukes.header"));
    if (items.empty()) {
        return reply.add(call.session.text("autonukes.empty"));
    }
    bool isShown = false;
    for (const Item &item : items) {
        std::optional<Section> section = _master.sections()->of(item.directory);
        if (wanted && (!section || section->name != wanted->name)) {
            continue;
        }
        reply.add(call.session.text("autonukes.item", {{"section", section ? section->name : ""},
                {"sectioncolor", section ? section->color : "15"}, {"dir", nameOf(item.directory)},
                {"path", item.directory}, {"timeleft", formatDuration(std::max<int64_t>(0, item.time - nowMillis()))},
                {"multiplier", std::to_string(item.multiplier)}, {"reason", item.reason}}));
        isShown = true;
    }
    if (!isShown) {
        reply.add(call.session.text("autonukes.section.empty", {{"section", wanted->name},
                {"sectioncolor", wanted->color}, {"nbrtotal", std::to_string(items.size())}}));
    }
    return reply;
}

Reply AutoNuke::removeFromQueue(Call &call) {
    std::unique_lock lock(_mutex);
    if (call.argument.empty()) {
        std::string count = std::to_string(_toNuke.size());
        _toNuke.clear();
        lock.unlock();
        return {200, call.session.text("autonukes.del.clear", {{"items", count}})};
    }
    lock.unlock();
    std::string path = resolvePath(call.session.directory(), call.argument);
    std::optional<Entry> directory = _master.vfs.find(path);
    if (!directory || !directory->isDirectory()) {
        return {501, call.session.text("autonukes.del.error", {{"path", path}})};
    }
    Values values{{"path", path}, {"dir", directory->name}};
    lock.lock();
    size_t removed = std::erase_if(_toNuke, [&](const Item &item) { return item.release == directory->path; });
    lock.unlock();
    return removed ? Reply(200, call.session.text("autonukes.del.success", values))
                   : Reply(500, call.session.text("autonukes.del.notfound", values));
}

Reply AutoNuke::scanSections(Call &call) {
    auto settings = this->settings();
    std::vector<Section> sections;
    if (!call.argument.empty()) {
        std::optional<Section> named = _master.sections()->named(call.argument, _master.vfs);
        if (!named) {
            return {500, "Invalid section, aborting"};
        }
        sections.push_back(*named);
    } else if (call.session.directory() == "/") {
        sections = _master.sections()->all(_master.vfs);
    } else if (std::optional<Section> section = sectionOf(*settings, call.session.directory())) {
        sections.push_back(*section);
    }
    std::erase_if(sections, [&](const Section &s) { return settings->excludedSections.count(s.name) != 0; });
    if (sections.empty()) {
        return {500, "Section excluded from autonuke scan, aborting"};
    }
    for (const Section &section : sections) {
        call.session.printText("200- " + call.session.text("autonukescan.start",
                {{"section", section.name}, {"sectioncolor", section.color}}) + "\r\n");
        if (call.session.shouldStop()) {
            return {200, call.session.text("autonukescan.aborted")};
        }
        std::vector<Entry> parents;
        for (const Entry &e : section.isDated ? _master.vfs.list(section.path)
                                              : std::vector<Entry>{_master.vfs.get(section.path)}) {
            if (e.isDirectory()) {
                parents.push_back(e);
            }
        }
        for (const Entry &parent : parents) {
            for (const Entry &release : _master.files.list(call.account(), parent.path)) {
                if (release.isDirectory() && !isExcluded(*settings, release)) {
                    std::lock_guard lock(_mutex);
                    if (std::find(_toCheck.begin(), _toCheck.end(), release.path) == _toCheck.end()) {
                        _toCheck.push_back(release.path);
                    }
                }
            }
        }
    }
    return {200, call.session.text("autonukescan.complete")};
}

} // namespace drftpd
