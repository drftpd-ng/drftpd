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

#include "find.h"

#include "lookup.h"

#include "nukes.h"
#include "session.h"
#include "text.h"

#include <algorithm>
#include <cstring>
#include <random>

namespace drftpd {

namespace {

using Words = Find::Words;

/** The words after SITE FIND. An option takes the next one, or all in quotes. */
class Arguments {
public:
    explicit Arguments(Words words) : _words(std::move(words)) {}

    bool isEmpty() const { return _next == _words.size(); }
    std::string next() { return _words[_next++]; }

    /** Of an option or action; empty when the next word is another one. */
    Words ofOption(const std::string &option) {
        if (isEmpty() || _words[_next].starts_with("-")) {
            return {};
        }
        std::string word = next();
        if (!word.starts_with("\"")) {
            return {word};
        }
        Words words;
        for (word.erase(0, 1); !word.ends_with("\""); word = next()) {
            words.push_back(word);
            if (isEmpty()) {
                throw Find::BadArgument("Invalid argument for " + option);
            }
        }
        words.push_back(word.substr(0, word.size() - 1));
        std::erase(words, "");
        return words;
    }

private:
    Words _words;
    size_t _next = 0;
};

int numberFrom(const Call &call, const char *key, const char *fallback) {
    std::string text = trim(call.setting(key, fallback));
    if (text.empty() || text.size() > 9 || text.find_first_not_of("0123456789") != std::string::npos) {
        throw std::runtime_error(std::string(key) + " of " + call.name + " is not a number: " + text);
    }
    return std::stoi(text);
}

/** Below 0 when the first one comes first; 0 also for a field that does not exist: then the paths decide. */
int compare(const std::string &field, const Entry &a, const Entry &b) {
    auto order = [](auto x, auto y) { return x < y ? -1 : int(x > y); };
    if (field == "lastmodified") {
        return order(a.lastModified, b.lastModified);
    }
    if (field == "size") {
        return order(a.size, b.size);
    }
    if (field == "nbrofslaves") {
        return order(a.slaves.size(), b.slaves.size());
    }
    if (field == "type") {
        return order(a.isFile(), b.isFile());
    }
    return field == "owner"        ? a.user.compare(b.user)
            : field == "group"      ? a.group.compare(b.group)
            : field == "parentpath" ? parentOf(a.path).compare(parentOf(b.path))
                                    : 0;
}

} // namespace

// ---- the search ----

std::vector<Entry> Find::search(const Query &query) const {
    std::vector<Entry> found;
    if (query.start == "/" && !query.type && query.conditions.empty()) {
        return found; // nothing was asked for; it is safer than all of the site, for -wipe and the like
    }
    auto look = [&](const Entry &entry) {
        if (!entry.isLink() && (!query.type || entry.type == *query.type)
                && std::all_of(query.conditions.begin(), query.conditions.end(),
                               [&](const auto &condition) { return condition(entry); })) {
            found.push_back(entry);
        }
    };
    const std::string below = query.start == "/" ? "/" : query.start + "/";
    if (query.name && _master.vfs.entryCount().second) {
        for (const Entry &entry : _master.vfs.named(*query.name)) {
            if (entry.path.starts_with(below)) {
                look(entry);
            }
        }
    } else {
        std::vector<std::string> directories{query.start};
        while (!directories.empty()) {
            std::string directory = directories.back();
            directories.pop_back();
            try {
                for (const Entry &entry : _master.vfs.list(directory)) {
                    look(entry);
                    if (entry.isDirectory()) {
                        directories.push_back(entry.path);
                    }
                }
            } catch (const VfsError &) {
                // deleted meanwhile
            }
        }
    }
    sort(query, found);
    return found;
}

void Find::sort(const Query &query, std::vector<Entry> &entries) {
    if (query.order == Query::Random) {
        std::shuffle(entries.begin(), entries.end(), std::mt19937(std::random_device()()));
        return;
    }
    std::sort(entries.begin(), entries.end(), [&](const Entry &x, const Entry &y) {
        const Entry &a = query.order == Query::Descending ? y : x, &b = query.order == Query::Descending ? x : y;
        int order = compare(query.sortField, a, b);
        return order != 0 ? order < 0 : a.path < b.path;
    });
}

bool Find::isVisible(const Call &call, const User &user, const Entry &entry) const {
    return lowerCase(trim(call.setting("observe.privpath", "true"))) != "true"
            || !_master.files.isHidden(user, entry.path, entry.isDirectory());
}

// ---- the commands ----

void Find::load(Host &) {
    addOptions();
    addActions();
    auto addCommand = [&](const char *name, auto run) {
        _master.commands.add(name, [run](Call &call) -> Reply {
            try {
                return run(call);
            } catch (const PatternError &e) {
                return {550, e.what()};
            }
        });
    };
    addCommand("Find.doFIND", [this](Call &call) { return find(call); });
    addCommand("Search.doSEARCH", [this](Call &call) { return quickSearch(call); });
}

/** SITE SEARCH and DUPE. */
Reply Find::quickSearch(Call &call) const {
    std::string name = trim(call.required());
    Query query;
    try {
        _options.at(call.setting("exact", "false") == "true" ? "exact" : "name").use(query, {name});
    } catch (const BadArgument &e) {
        return {550, e.what()};
    }
    std::string type = trim(call.setting("type", ""));
    if (type == "d" || type == "f") {
        query.type = type == "d" ? Entry::Directory : Entry::File;
    } else if (!type.empty()) {
        logError("The type of " + call.name + " in the configuration is d, f or not there, not " + type);
        return {500, "Internal Server error occurred, stopping execution"};
    }
    size_t limit = size_t(numberFrom(call, "limit", "5"));
    User user = call.account();
    Reply reply(200, "Search complete");
    for (const Entry &entry : search(query)) {
        if (reply.lines.size() == limit) {
            break;
        }
        if (isVisible(call, user, entry)) {
            reply.add(call.session.text("search.item", {{"name", entry.name}, {"path", entry.path},
                    {"owner", entry.user}, {"group", entry.group}, {"size", formatBytes(entry.size)}}));
        }
    }
    std::string header = reply.lines.empty() ? call.session.text("search.empty")
            : call.session.text("search.header", {{"limit", std::to_string(limit)},
                                                  {"results", std::to_string(reply.lines.size())}});
    reply.lines.insert(reply.lines.begin(), header);
    return reply;
}

bool Find::mayUse(const Call &call, const std::string &action, const std::string &fallback) {
    std::string permission = fallback;
    for (const auto &[key, value] : call.settings) {
        if (compareIgnoreCase(key, action) == 0) {
            permission = value;
        }
    }
    User user = call.account();
    return Permission(permission).allows(&user, call.master.accounts);
}

Reply Find::find(Call &call) {
    call.required();
    Arguments arguments(call.words());
    if (arguments.isEmpty()) {
        throw ImproperUsage();
    }
    Query query;
    query.limit = numberFrom(call, "limit.default", "5");
    query.mostResults = numberFrom(call, "limit.max", "20");
    std::vector<Action> actions;
    bool isFirst = true;
    for (; !arguments.isEmpty(); isFirst = false) {
        std::string word = arguments.next(), lower = lowerCase(word);
        if (isFirst && (lower == "options" || lower == "actions")) {
            Reply reply(200, "The following " + lower + " are available:");
            if (lower == "options" && !arguments.isEmpty()) {
                auto option = _options.find(arguments.next());
                if (option == _options.end()) {
                    throw ImproperUsage();
                }
                return {200, option->second.help};
            }
            std::string line;
            auto add = [&](const std::string &name, bool isLast) {
                line += (line.empty() ? "-" : ", -") + name;
                if (line.size() > 80 || isLast) {
                    reply.add(line);
                    line.clear();
                }
            };
            for (auto it = _options.begin(); lower == "options" && it != _options.end(); ++it) {
                add(it->first, std::next(it) == _options.end());
            }
            for (auto it = _actions.begin(); lower == "actions" && it != _actions.end(); ++it) {
                add(it->first, std::next(it) == _actions.end());
            }
            return reply;
        }
        std::string name = word.starts_with("-") ? word.substr(1) : "";
        auto option = _options.find(name);
        auto action = _actions.find(name);
        if (option == _options.end() && action == _actions.end()) {
            throw ImproperUsage();
        }
        try {
            if (option != _options.end()) {
                Words words = arguments.ofOption(word);
                if (words.empty() && option->second.needsArgument) {
                    return {501, "Missing argument for " + word + " option"};
                }
                option->second.use(query, words);
                continue;
            }
            const auto &[actionName, type] = *action;
            if (!mayUse(call, actionName, type.permission)) {
                return {500, "You do not have the proper permissions for " + word};
            }
            actions.push_back({actionName, type.forFiles, type.forDirectories, type.make(arguments.ofOption(word))});
        } catch (const BadArgument &e) {
            return {501, e.what()};
        }
    }
    if (query.dupes == Query::None && actions.empty()) {
        throw ImproperUsage();
    }
    if (query.dupes != Query::None && !query.filesOnly.empty()) {
        return {500, "Option " + query.filesOnly + " only matches files and can not be combined with -dupe, dupes are "
                     "directories"};
    }

    std::vector<Entry> entries;
    if (query.dupes != Query::None) {
        for (const Action &action : actions) { // before a long search
            const std::string &name = action.name;
            if (name != "print" && name != "printf" && name != "wipe" && name != "nuke") {
                return {500, "Action -" + name + " can not be combined with -dupe, only -print, -printf, -wipe and "
                             "-nuke can"};
            }
            if (!name.starts_with("print") && !mayUse(call, "dupe" + name, "=siteop")) {
                return {500, "You do not have the proper permissions for -dupe -" + name};
            }
        }
    }
    User user = call.account();
    entries = search(query);
    if (query.dupes != Query::None) {
        std::erase_if(entries, [&](const Entry &entry) { return !isVisible(call, user, entry); });
        return findDupes(call, query, actions, entries);
    }

    Reply reply(200, "Find complete!");
    int results = 0;
    for (const Entry &seen : entries) {
        if (results == query.limit) {
            break;
        }
        std::optional<Entry> entry = isVisible(call, user, seen) ? _master.vfs.find(seen.path) : std::nullopt;
        if (!entry || entry->type != seen.type) {
            continue;
        }
        for (const Action &action : actions) {
            if (entry->isFile() ? action.forFiles : action.forDirectories) {
                Outcome outcome = action.run(call, *entry);
                if (!outcome.text.empty() && (!query.isQuiet || outcome.failed)) {
                    drftpd::addText(reply, outcome.text);
                }
            }
        }
        ++results;
    }
    reply.lines.insert(reply.lines.begin(), results == 0 ? call.session.text("find.empty")
            : call.session.text("find.header", {{"limit", std::to_string(query.limit)},
                                                {"results", std::to_string(results)}}));
    return reply;
}

// ---- the actions ----

std::set<std::string> Find::slavesFrom(const Words &names) const {
    std::set<std::string> slaves;
    for (const std::string &name : names) {
        SlavePtr slave = _master.slaves.find(name);
        if (!slave) {
            throw BadArgument("Unknown slave: " + name);
        }
        slaves.insert(slave->name());
    }
    return slaves;
}

void Find::addText(const std::string &name, std::function<std::string(const Entry &)> textOf) {
    _actions[name] = {false, true, "*", [textOf](const Words &) {
        return [textOf](Call &, const Entry &entry) { return Outcome{textOf(entry)}; };
    }};
}

void Find::addActions() {
    using Run = std::function<Outcome(Call &, const Entry &)>;
    _actions["print"] = {true, true, "*", [](const Words &) -> Run {
        return [](Call &, const Entry &entry) { return Outcome{entry.path}; };
    }};
    _actions["printf"] = {true, true, "*", [](const Words &words) -> Run {
        if (words.empty()) {
            throw BadArgument("Missing argument for -printf action");
        }
        return [format = join(words, " ")](Call &, const Entry &entry) {
            std::string parent = parentOf(entry.path), text;
            for (size_t i = 0; i < format.size(); i++) {
                char c = format[i] == '#' && i + 1 < format.size() ? format[i + 1] : 0;
                if (c == 0 || !strchr("fpsugtxHh", c)) {
                    text += format[i];
                    continue;
                }
                ++i;
                text += c == 'f' ? entry.name : c == 'p' ? entry.path : c == 's' ? formatBytes(entry.size)
                      : c == 'u' ? entry.user : c == 'g' ? entry.group : c == 't' ? formatDate(entry.lastModified)
                      : c == 'H' ? nameOf(parent) : c == 'h' ? parent
                      : entry.isFile() ? "[" + join(entry.slaves, ", ") + "]" : "no slaves";
            }
            return Outcome{text};
        };
    }};
    _actions["delete"] = {true, false, "*", [](const Words &) -> Run {
        return [](Call &call, const Entry &entry) -> Outcome {
            try {
                call.master.files.checkDelete(call.account(), entry);
                call.master.files.remove(entry);
            } catch (const AccessDenied &) {
                return {"Access denied for " + entry.path, true};
            } catch (const VfsError &) {
                return {};
            }
            call.removed.push_back(entry);
            if (!revokeUpload(call.master, entry)) {
                return {"Deleted " + entry.path + " - User " + entry.user
                                + " does not exist, cannot remove credits on deletion", true};
            }
            return {"Deleted " + entry.path};
        };
    }};
    _actions["wipe"] = {true, true, "=siteop", [](const Words &) -> Run {
        return [](Call &call, const Entry &entry) -> Outcome {
            try {
                call.master.files.checkWipe(call.account(), entry);
                call.master.files.remove(entry);
            } catch (const AccessDenied &) {
                return {"You do not have the proper permissions to wipe " + entry.path, true};
            } catch (const VfsError &) {
                return {};
            }
            call.removed.push_back(entry);
            return {"Wiped " + entry.path};
        };
    }};
    _actions["nuke"] = {false, true, "=siteop", [](const Words &words) -> Run {
        if (words.empty()) {
            throw BadArgument("Missing argument for -nuke action");
        }
        if (words[0].size() > 9 || words[0].find_first_not_of("0123456789") != std::string::npos) {
            throw BadArgument("Invalid multiplier: " + words[0]);
        }
        int multiplier = std::stoi(words[0]);
        std::string reason = join({words.begin() + 1, words.end()}, " ");
        return [multiplier, reason](Call &call, const Entry &entry) -> Outcome {
            for (const Nuke &nuke : call.master.nukes.all()) {
                if (nameOf(nuke.path) == nameOf(Nukes::withoutPrefix(entry.path))) {
                    return {"Access denied - " + nuke.path + " already nuked for '" + nuke.reason + "'", true};
                }
            }
            try {
                return {"Successfully nuked " + call.master.nukes.nuke(entry.path, multiplier, reason, call.user).path};
            } catch (const NukeError &e) {
                return {"Nuke failed for " + entry.path + ": " + e.what(), true};
            }
        };
    }};
    _actions["unnuke"] = {false, true, "=siteop", [](const Words &words) -> Run {
        return [reason = join(words, " ")](Call &call, const Entry &entry) -> Outcome {
            try {
                return {"Successfully unnuked " + call.master.nukes.unnuke(entry.path, reason, call.user).path};
            } catch (const NukeError &e) {
                return {"Unnuke failed for " + entry.path + ": " + e.what(), true};
            }
        };
    }};
    _actions["deletefromslaves"] = {true, false, "=siteop", [this](const Words &words) -> Run {
        if (words.empty()) {
            throw BadArgument("Missing argument for -deletefromslaves action");
        }
        return [slaves = slavesFrom(words)](Call &call, const Entry &entry) -> Outcome {
            std::vector<std::string> done;
            for (const std::string &slave : entry.slaves) {
                if (!slaves.count(slave)) {
                    continue;
                }
                if (done.size() + 1 == entry.slaves.size()) {
                    return {entry.path + " stays on " + slave + (done.empty() ? "" : ", deleted from " + join(done, ","))
                                    + ": this is the last copy", true};
                }
                try {
                    call.master.files.removeCopy(entry.path, slave);
                } catch (const VfsError &e) {
                    return {e.what(), true};
                }
                done.push_back(slave);
            }
            return {done.empty() ? "" : entry.path + " deleted from " + join(done, ",")};
        };
    }};
    if (!_jobs) {
        return;
    }
    _actions["sendtoslaves"] = {true, false, "=siteop", [this](const Words &words) -> Run {
        if (words.size() < 2) {
            throw BadArgument("Missing argument for -sendtoslaves action");
        }
        int copies = 0, priority = 0;
        try {
            copies = int(parseLong(words[0]));
            priority = words.size() > 2 ? int(parseLong(words[2])) : 0;
        } catch (const std::invalid_argument &) {
            throw BadArgument("Invalid number in the argument for -sendtoslaves");
        }
        Words names;
        for (size_t start = 0; start <= words[1].size();) {
            size_t end = std::min(words[1].find(',', start), words[1].size());
            names.push_back(words[1].substr(start, end - start));
            start = end + 1;
        }
        return [this, copies, priority, slaves = slavesFrom(names)](Call &, const Entry &entry) -> Outcome {
            try {
                _jobs->add(entry.path, slaves, priority, copies);
                return {entry.name + " added to jobqueue"};
            } catch (const std::exception &e) {
                return {entry.name + ": " + e.what(), true};
            }
        };
    }};
}

} // namespace drftpd
