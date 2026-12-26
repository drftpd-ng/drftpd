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

#include "archive.h"

#include "session.h"

#include <algorithm>

namespace drftpd {

namespace {

const std::string UNKNOWN = "UNKNOWN";

bool isBelow(const std::string &path, const std::string &directory) { // or the directory itself
    return directory == "/" || (path.starts_with(directory)
            && (path.size() == directory.size() || path[directory.size()] == '/'));
}

bool isOn(const Properties &config, const std::string &key) {
    std::string value = lowerCase(trim(config.get(key, "")));
    return value == "true" || value == "yes" || value == "on" || value == "1";
}

/** A pattern that is wrong counts as one that is not there. */
Pattern patternFrom(const Properties &config, const std::string &key, const std::string &fallback) {
    std::string regex = trim(config.get(key, ""));
    if (!regex.empty()) {
        try {
            return Pattern(regex);
        } catch (const PatternError &e) {
            logWarn("archive.conf: " + key + ": " + e.what());
        }
    }
    return Pattern(fallback);
}

/** What the first group matches, or nothing. */
std::string firstGroup(const Pattern &pattern, const std::string &name) {
    auto groups = pattern.groups(name);
    return groups && groups->size() > 1 ? (*groups)[1] : "";
}

} // namespace

// ---- the configuration ----

const std::map<std::string, Archive::Type, IgnoreCaseLess> &Archive::types() {
    static const std::map<std::string, Type, IgnoreCaseLess> types{
            {"ConstantMirroring", Type::ConstantMirroring}, {"MoveReleaseToSpecificFolder", Type::ToFolder},
            {"MoveReleaseToMostFreeSlaves", Type::ToMostFree}, {"MoveReleaseToSpecificSlaves", Type::ToSpecific},
            {"MoveReleaseOffSlavesToMostFreeSlaves", Type::OffSlavesToMostFree},
            {"MoveReleaseOffMultipleSlavesToSpecificSlaves", Type::OffSlavesToSpecific}};
    return types;
}

void Archive::load(Host &) {
    reload();
    auto &commands = _master.commands;
    commands.add("ArchiveCommandHandler.doARCHIVE", [this](Call &call) { return add(call); });
    commands.add("ArchiveCommandHandler.doLISTARCHIVETYPES", [](Call &) {
        Reply reply = replies::ok();
        for (const auto &type : types()) {
            reply.add(std::to_string(reply.lines.size() + 1) + ": " + type.first);
        }
        return reply;
    });
    commands.add("ArchiveCommandHandler.doLISTQUEUE", [this](Call &call) { return showQueue(call); });
    commands.before("SITE DELSLAVE", 100, [this](Call &call) { return checkDelete(call); });
    _master.selectionFilters["directoryspace"] = [this](const Properties &p, const std::string &number) {
        return spaceFilter(p, number);
    };
    _worker = std::thread([this] { work(); });
}

void Archive::unload() {
    {
        std::lock_guard lock(_mutex);
        _stopping = true;
    }
    _wake.notify_all();
    if (_worker.joinable()) {
        _worker.join();
    }
}

void Archive::reload() {
    auto config = std::make_shared<const Properties>(Properties::loadConfig("plugins/archive.conf"));
    int64_t cycle = parseMinutes(trim(config->get("cycletime", "30")));
    int64_t limit = parseLong(trim(config->get("maxConcurrentActions", "10")));
    if (cycle <= 0) {
        throw std::runtime_error("archive.conf: cycletime must be at least 1");
    }
    std::lock_guard lock(_mutex);
    _config = config;
    _cycle = cycle;
    _next = nowMillis() + cycle;
    _limit = size_t(std::max<int64_t>(limit, 1));
}

std::shared_ptr<const Properties> Archive::config() const {
    std::lock_guard lock(_mutex);
    return _config;
}

Archive::Rule Archive::ruleFrom(const Properties &config, const std::string &number) const {
    auto text = [&](const char *key, const char *fallback) { return trim(config.get(number + key, fallback)); };
    std::string name = text("type", "");
    auto type = types().find(name);
    if (type == types().end()) {
        throw std::runtime_error("there is no type " + name);
    }
    Rule rule{type->second, type->first, {}, parseLong(text("archiveafter", "0")) * 60000,
              parseLong(text("ignoreafter", "-1")) * 60000, int(std::max<int64_t>(1, parseLong(text("repeat", "1")))),
              patternFrom(config, number + "archiveregex", ".*"), {}, isOn(config, number + "skipincomplete"),
              isOn(config, number + "skipnuked"), slavesFrom(config, number + "slavename."),
              slavesFrom(config, number + "offofslave."), int(parseLong(text("numofslaves", "0"))),
              int(parseLong(text("priority", "3"))), parseLong(text("slavedeadafter", "0")) * 60000, "",
              text("todirectorytype", ""), patternFrom(config, number + "rlsregex", "(?i)(.*)(\\.|-|_)S\\d.*")};
    if (text("scansubdirs", "0") == "1") {
        rule.inside = patternFrom(config, number + "scansubdirsregex",
                                  "(?i)^(season.*|(\\d+|\\d+\\W\\d+|\\d+\\W\\d+\\W\\d+)$)");
    }
    if (std::string folder = text("todirectory", ""); !folder.empty()) {
        std::optional<Section> section = _master.sections()->named(folder, _master.vfs);
        if (section && section->current != "/") {
            rule.folder = section->current;
        } else if (folder[0] == '/' && _master.vfs.find(parentOf(resolvePath("/", folder)))) {
            rule.folder = resolvePath("/", folder);
        } else {
            throw std::runtime_error("todirectory is not a section, nor the path of a directory in one that exists: "
                    + folder);
        }
    }
    if (rule.type == Type::ToFolder) {
        if (rule.folder.empty()) {
            throw std::runtime_error("it has no todirectory");
        }
        return rule;
    }
    std::erase_if(rule.offSlaves, [&](const std::string &slave) { return rule.slaves.count(slave) != 0; });
    if (rule.type == Type::OffSlavesToMostFree && rule.offSlaves.empty()) {
        throw std::runtime_error("it has no offofslave.1");
    }
    if (rule.copies < 1 || size_t(rule.copies) > rule.slaves.size()) {
        throw std::runtime_error("numofslaves must be from 1 to the number of slaves in slavename.1 and so on");
    }
    return rule;
}

std::set<std::string> Archive::slavesFrom(const Properties &config, const std::string &key) const {
    std::set<std::string> slaves;
    for (int i = 1; const std::string *name = config.find(key + std::to_string(i)); i++) {
        if (SlavePtr slave = _master.slaves.find(trim(*name))) {
            slaves.insert(slave->name());
        } else {
            logWarn("archive.conf: " + key + std::to_string(i) + ": there is no slave " + *name);
        }
    }
    return slaves;
}

// ---- the worker ----

void Archive::work() {
    std::unique_lock lock(_mutex);
    while (!_stopping) {
        bool isTime = nowMillis() >= _next;
        if (isTime) {
            _next = nowMillis() + _cycle;
        }
        lock.unlock();
        if (isTime) {
            startCycle();
        }
        lock.lock();
        std::vector<ActionPtr> actions = _actions;
        lock.unlock();
        for (const ActionPtr &action : actions) {
            bool goesOn = false;
            try {
                goesOn = step(*action);
            } catch (const std::exception &e) {
                logError("Archiving " + action->directory + ": " + e.what());
            }
            if (!goesOn) {
                std::lock_guard change(_mutex);
                std::erase(_actions, action);
            }
        }
        lock.lock();
        _wake.wait_for(lock, std::chrono::seconds(1), [this] { return _stopping; });
    }
}

void Archive::startCycle() {
    auto config = this->config();
    for (int i = 1; config->find(std::to_string(i) + ".type"); i++) {
        const std::string number = std::to_string(i);
        try {
            Action action{"", number, ruleFrom(*config, number + ".")};
            std::string name = trim(config->get(number + ".section", ""));
            action.rule.section = _master.sections()->named(name, _master.vfs);
            if (!action.rule.section) {
                throw std::runtime_error("there is no section " + name);
            }
            action.left = action.rule.repeat;
            std::lock_guard lock(_mutex);
            if (std::none_of(_actions.begin(), _actions.end(), [&](const ActionPtr &a) { return a->number == number; })) {
                action.id = std::to_string(++_lastId);
                _actions.push_back(std::make_shared<Action>(std::move(action)));
            }
        } catch (const std::exception &e) {
            logError("archive.conf: number " + number + " is skipped: " + e.what());
        }
    }
}

bool Archive::step(Action &action) {
    if (!action.jobs.empty()) {
        if (_jobs.count(action.jobs) > 0) {
            return true;
        }
        end(action);
    }
    while (action.left > 0) {
        {
            std::lock_guard lock(_mutex);
            size_t active = size_t(std::count_if(_actions.begin(), _actions.end(),
                                                 [](const ActionPtr &a) { return !a->jobs.empty(); }));
            if (_stopping || active >= _limit) {
                return true;
            }
        }
        if (!begin(action)) {
            return false;
        }
        if (!action.jobs.empty()) {
            return true;
        }
        end(action);
    }
    return false;
}

bool Archive::begin(Action &action) {
    const Rule &rule = action.rule;
    std::string directory = action.directory.empty() ? oldest(action) : action.directory;
    if (directory.empty() || !busyWith(directory, &action).empty()) {
        return false;
    }
    std::set<std::string> destinations;
    if (rule.type != Type::ToFolder) {
        destinations = this->destinations(rule);
        if (destinations.size() < size_t(rule.copies)) {
            logWarn(rule.typeName + " waits with " + directory + ": there are only "
                    + std::to_string(destinations.size()) + " slaves for " + std::to_string(rule.copies) + " copies");
            return false;
        }
    }
    {
        std::lock_guard lock(_mutex);
        action.directory = directory;
        action.started = nowMillis();
    }
    if (rule.type != Type::ToFolder) {
        send(action, destinations);
    }
    announce("start", action, {{"files", std::to_string(action.jobs.size())}});
    logInfo("Archiving " + directory + " with " + rule.typeName + ", " + std::to_string(action.jobs.size()) + " files");
    return true;
}

void Archive::end(Action &action) {
    try {
        if (action.rule.folder.empty()) {
            announce("finish", action, {});
        } else {
            announce("finish.move", action, {{"destdir", parentOf(move(action.rule, action.directory))}});
        }
        logInfo("Archived " + action.directory + " in " + std::to_string((nowMillis() - action.started) / 1000)
                + " seconds");
    } catch (const VfsError &e) {
        logError("Archiving " + action.directory + " has failed: " + e.what());
        announce("failed", action, {{"reason", e.what()}});
        action.failed.insert(action.directory);
    }
    std::lock_guard lock(_mutex);
    action.directory.clear();
    action.jobs.clear();
    action.left--;
}

void Archive::announce(const std::string &what, const Action &action, Values values) const {
    values.insert({{"type", action.rule.typeName}, {"rls", nameOf(action.directory)},
            {"srcdir", parentOf(action.directory)}, {"time", formatDuration(nowMillis() - action.started)}});
    _master.announce("archive_" + what.substr(0, what.find('.')), action.directory,
                     [key = "archive." + what, values](Announcer &to) { to.say(key, values); });
}

std::string Archive::busyWith(const std::string &directory, const Action *except) const {
    std::lock_guard lock(_mutex);
    for (const ActionPtr &action : _actions) {
        if (action.get() != except && !action->jobs.empty()
                && (isBelow(directory, action->directory) || isBelow(action->directory, directory))) {
            return action->directory;
        }
    }
    return "";
}

// ---- which release is next ----

/** The directory of the section, or one between it and that of today. */
bool Archive::isOfSection(const Section &section, const std::string &directory) {
    return directory == "/" || directory == section.path
            || (isBelow(directory, section.path) && isBelow(section.current, directory));
}

std::string Archive::oldest(const Action &action) {
    const Rule &rule = action.rule;
    std::vector<Entry> candidates;
    auto directoriesIn = [&](const std::string &path) {
        std::vector<Entry> directories = _master.vfs.list(path);
        std::erase_if(directories, [](const Entry &entry) { return !entry.isDirectory(); });
        return directories;
    };
    for (const Entry &directory : directoriesIn(rule.section->path)) {
        if (!rule.inside) {
            candidates.push_back(directory);
            continue;
        }
        for (const Entry &below : directoriesIn(directory.path)) {
            if (rule.inside->matches(below.name)) {
                std::vector<Entry> more = directoriesIn(below.path);
                candidates.insert(candidates.end(), more.begin(), more.end());
            } else {
                candidates.push_back(below);
            }
        }
    }
    std::stable_sort(candidates.begin(), candidates.end(),
                     [](const Entry &a, const Entry &b) { return a.created < b.created; });
    for (const Entry &directory : candidates) {
        try {
            if (isDue(action, directory)) {
                return directory.path;
            }
        } catch (const VfsError &) { // deleted meanwhile
        }
    }
    return "";
}

bool Archive::isDue(const Action &action, const Entry &directory) {
    const Rule &rule = action.rule;
    int64_t age = nowMillis() - directory.created;
    if (age <= rule.after || (rule.ignoreAfter >= 0 && age >= rule.ignoreAfter)
            || isOfSection(*rule.section, directory.path) || action.failed.count(directory.path)
            || !rule.releases.matches(directory.name) || !busyWith(directory.path, &action).empty()) {
        return false;
    }
    if (!rule.folder.empty() && (isBelow(rule.folder, directory.path) || isBelow(directory.path, rule.folder))) {
        return false; // it is there
    }
    if (rule.skipsNuked && (directory.name.starts_with(Nukes::PREFIX) || _master.nukes.find(directory.path))) {
        return false;
    }
    if (rule.skipsIncomplete && !isComplete(directory.path)) {
        return false;
    }
    std::optional<bool> isDone = rule.type == Type::ToFolder ? true : isArchived(rule, directory.path);
    return isDone && (!*isDone || !rule.folder.empty());
}

bool Archive::isComplete(const std::string &directory) {
    try {
        std::optional<Sfv> sfv = _releases.sfv(directory);
        if (sfv && _releases.status(*sfv, directory).missing() > 0) {
            return false;
        }
    } catch (const SlaveUnavailable &) {
        return false;
    } catch (const SlaveFailure &) {
        return false;
    }
    std::vector<Entry> content = _master.vfs.list(directory);
    return std::all_of(content.begin(), content.end(),
                       [&](const Entry &entry) { return !entry.isDirectory() || isComplete(entry.path); });
}

std::optional<bool> Archive::isArchived(const Rule &rule, const std::string &directory) {
    bool isDone = true, isOffline = false;
    _master.files.walk(_master.vfs.get(directory), [&](const Entry &file) {
        if (file.isFile()) {
            isOffline |= rule.type != Type::ConstantMirroring && _master.slaves.available(file.slaves).empty();
            isDone = isDone && isArchivedFile(rule, file);
        }
    });
    return isOffline ? std::nullopt : std::optional(isDone);
}

bool Archive::isArchivedFile(const Rule &rule, const Entry &file) const {
    int listed = 0, others = 0, off = 0;
    for (const std::string &name : file.slaves) {
        SlavePtr slave = _master.slaves.find(name);
        bool isAvailable = slave && slave->isAvailable();
        if (rule.type == Type::ConstantMirroring && rule.deadAfter > 0 && !isAvailable
                && (!slave || nowMillis() - slave->lastOnline() > rule.deadAfter)) {
            continue;
        }
        (rule.slaves.count(name) ? listed : others)++;
        off += isAvailable && rule.offSlaves.count(name);
    }
    switch (rule.type) {
        case Type::ConstantMirroring: case Type::OffSlavesToSpecific: return others == 0 && listed == rule.copies;
        case Type::OffSlavesToMostFree: return off == 0;
        default: return listed >= rule.copies;
    }
}

// ---- to the slaves and the directory ----

std::set<std::string> Archive::destinations(const Rule &rule) const {
    if (rule.type != Type::ToMostFree && rule.type != Type::OffSlavesToMostFree) {
        return rule.slaves;
    }
    std::vector<std::pair<int64_t, std::string>> free; // negative, so that the most is first
    for (const std::string &name : rule.slaves) {
        SlavePtr slave = _master.slaves.find(name);
        std::optional<SlaveStatus> status = slave && slave->isAvailable() ? slave->status() : std::nullopt;
        if (status) {
            free.emplace_back(-status->free, name);
        }
    }
    std::sort(free.begin(), free.end());
    std::set<std::string> names;
    for (size_t i = 0; i < free.size() && i < size_t(rule.copies); i++) {
        names.insert(free[i].second);
    }
    return names;
}

void Archive::send(Action &action, const std::set<std::string> &destinations) {
    const Rule &rule = action.rule;
    std::set<int64_t> jobs;
    _master.files.walk(_master.vfs.get(action.directory), [&](const Entry &file) {
        if (!file.isFile() || file.uploading) {
            return;
        }
        std::set<std::string> slaves = destinations;
        int copies = rule.copies;
        if (rule.type == Type::OffSlavesToMostFree) {
            bool isOff = false;
            for (const std::string &name : file.slaves) { // the other ones keep it
                if (rule.offSlaves.count(name)) {
                    isOff = true;
                } else {
                    slaves.insert(name);
                }
            }
            if (!isOff) {
                return;
            }
            copies = int(slaves.size());
        }
        try {
            jobs.insert(_jobs.add(file.path, slaves, rule.priority, copies));
        } catch (const VfsError &) { // deleted meanwhile
        }
    });
    std::lock_guard lock(_mutex);
    action.jobs = std::move(jobs);
}

std::string Archive::move(const Rule &rule, const std::string &directory) {
    Entry from = _master.vfs.get(directory);
    std::string below = folderIn(rule, from.name), folder = below.empty() ? rule.folder : joinPath(rule.folder, below);
    _master.vfs.createDirectories(folder);
    std::string to = joinPath(_master.vfs.get(folder).path, from.name);
    _master.files.moveOrMerge(from, to);
    _master.vfs.setLastModified(to, from.lastModified);
    return to;
}

/** The path in the folder; empty for the folder itself. */
std::string Archive::folderIn(const Rule &rule, const std::string &name) {
    const std::string &type = rule.folderType;
    size_t colon = type.find(':');
    std::string kind = lowerCase(type.substr(0, colon)), detail = colon == std::string::npos ? "" : type.substr(colon + 1);
    if (kind == "alpha") {
        char c = name[0];
        bool isLetter = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
        return c >= '0' && c <= '9' ? "0-9" : isLetter ? std::string(1, char(c & ~0x20)) : UNKNOWN;
    }
    std::string path;
    if (kind == "dated" && !detail.empty()) {
        time_t now = time(nullptr);
        tm local{};
        localtime_r(&now, &local);
        return DatePattern(detail, true).format(local);
    } else if (kind == "regex") {
        path = firstGroup(Pattern(detail), name);
    } else if (kind == "rls") {
        path = fill(detail, rule, name);
    } else {
        if (!type.empty()) {
            logWarn("archive.conf: there is no todirectorytype " + type);
        }
        return "";
    }
    for (const std::string &part : split(path, '/')) {
        if (!isLegalName(part)) {
            return UNKNOWN;
        }
    }
    return path.empty() ? UNKNOWN : path;
}

/** "${rls}/${rls}.Season.${season}" with the parts of the name; empty when the name does not have them. */
std::string Archive::fill(std::string text, const Rule &rule, const std::string &name) {
    static const Pattern season("(?i)(.*\\.|\\-|_)s(\\d|\\d\\d)((\\.|\\-|_)(e|d)|(e|d)).*");
    static const Pattern episode("(?i)(.*\\.|\\-|_)s\\d.*e(\\d|\\d\\d)(\\.|\\-|_).*");
    std::string filled;
    for (size_t start; (start = text.find("${")) != std::string::npos;) {
        size_t end = text.find('}', start);
        if (end == std::string::npos) {
            break;
        }
        std::string key = text.substr(start + 2, end - start - 2), value;
        if (key == "rls") {
            value = firstGroup(rule.releaseName, name);
        } else if (key == "season" || key == "episode") {
            auto groups = (key == "season" ? season : episode).groups(name);
            value = groups ? (*groups)[2] : "";
            value = value.size() == 1 ? "0" + value : value;
        } else if (key.starts_with("regex:")) {
            // The regular expression may have braces, too
            for (int open = std::count(key.begin(), key.end(), '{') - std::count(key.begin(), key.end(), '}');
                    open > 0 && (end = text.find('}', end + 1)) != std::string::npos; open--) {
            }
            if (end == std::string::npos) {
                return "";
            }
            value = firstGroup(Pattern(text.substr(start + 8, end - start - 8)), name);
        }
        if (value.empty()) {
            return "";
        }
        filled += text.substr(0, start) + value;
        text = text.substr(end + 1);
    }
    return filled + text;
}

// ---- commands ----

Reply Archive::add(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    if (words.size() < 2) {
        throw ImproperUsage();
    }
    std::map<std::string, std::string> values{{"dirname", words[0]}, {"baddir", words[0]}, {"archivetypename", words[1]}};
    Reply reply = replies::ok();
    auto answer = [&](const std::string &key) { return reply.add(call.session.text(key, values)); };
    Properties config;
    config.set("type", words[1]);
    for (size_t i = 2; i < words.size(); i++) {
        size_t equals = words[i].find('=');
        if (equals == std::string::npos || equals == 0 || equals + 1 == words[i].size()) {
            return {500, words[i] + " is not a property, such as slavename.1=myslave"};
        }
        config.set(lowerCase(words[i].substr(0, equals)), words[i].substr(equals + 1));
    }
    Entry directory;
    try {
        directory = _master.files.get(call.account(), resolvePath(call.session.directory(), words[0]));
    } catch (const VfsError &) {
        return answer("baddir");
    }
    if (!directory.isDirectory()) {
        return reply.add("Archive only works on Directories");
    }
    std::optional<Section> section = _master.sections()->of(directory.path);
    if (!section && directory.path != "/") {
        values["exception"] = "it is in no section";
        return answer("badarchivetype");
    }
    if (!section || isOfSection(*section, directory.path)) {
        return reply.add("Refusing to archive " + directory.path + ": it is a section base/dated directory (or the root),"
                " not a release. Please specify a release directory inside the section.");
    }
    try {
        Action action{"", "", ruleFrom(config, "")};
        if (std::string busy = busyWith(directory.path, nullptr); !busy.empty()) {
            values["exception"] = busy + " is already being archived";
            return answer("fail");
        }
        action.rule.section = section;
        action.directory = directory.path;
        std::lock_guard lock(_mutex);
        action.id = std::to_string(++_lastId);
        _actions.push_back(std::make_shared<Action>(std::move(action)));
    } catch (const std::exception &e) {
        values["exception"] = e.what();
        return answer("badarchivetype");
    }
    return answer("success");
}

Reply Archive::showQueue(Call &call) const {
    Reply reply = replies::ok();
    bool isDetailed = equalsIgnoreCase(call.argument, "details");
    if (!isDetailed && !call.argument.empty()) {
        reply.add("Incorrect arguments detected, ignoring");
    }
    size_t active = 0, total = 0;
    std::lock_guard lock(_mutex);
    for (const ActionPtr &action : _actions) {
        total++;
        active += !action->jobs.empty();
        if (isDetailed) {
            reply.add(call.session.text("archivequeuedetail", {{"uuid", action->id},
                    {"archivetypename", action->rule.typeName + " of " + action->directory},
                    {"jobs", std::to_string(action->jobs.size())}}));
        }
    }
    return reply.add(call.session.text("archivequeuestats",
                                       {{"activejobs", std::to_string(active)}, {"totaljobs", std::to_string(total)}}));
}

std::optional<Reply> Archive::checkDelete(Call &call) const {
    std::vector<std::string> words = call.words();
    auto config = this->config();
    for (int i = 1; !words.empty() && config->find(std::to_string(i) + ".type"); i++) {
        for (const char *key : {".slavename.", ".offofslave."}) {
            for (int j = 1; auto name = config->find(std::to_string(i) + key + std::to_string(j)); j++) {
                if (trim(*name) == words[0]) {
                    return Reply(550, "Slave " + words[0]
                            + " is still referenced in Archive configuration, not allowing delete");
                }
            }
        }
    }
    return std::nullopt;
}

/** For slaves that would not have the space for what is being archived in the section. */
Selection::Filter Archive::spaceFilter(const Properties &config, const std::string &number) {
    int64_t assign = parseLong(trim(config.require(number + ".assign")));
    return [this, assign](std::vector<Candidate> &slaves, const SelectionRequest &request) {
        std::optional<Section> section = _master.sections()->of(parentOf(request.path));
        std::vector<std::string> directories;
        {
            std::lock_guard lock(_mutex);
            for (const ActionPtr &action : _actions) {
                if (section && !action->directory.empty() && isBelow(action->directory, section->path)) {
                    directories.push_back(action->directory);
                }
            }
        }
        int64_t needed = 0;
        std::map<std::string, int64_t> present;
        for (const std::string &directory : directories) {
            if (std::optional<Entry> entry = _master.vfs.find(directory)) {
                needed += entry->size;
                _master.files.walk(*entry, [&](const Entry &file) {
                    for (const std::string &slave : file.slaves) {
                        present[slave] += file.size;
                    }
                });
            }
        }
        for (Candidate &slave : slaves) {
            if (needed > 0 && slave.status.free + present[slave.name] < needed) {
                slave.score -= assign;
            }
        }
    };
}

} // namespace drftpd
