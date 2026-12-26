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
#include "nukes.h"

#include "master.h"

#include <algorithm>
#include <unistd.h>

namespace drftpd {

const std::string Nukes::PREFIX = "[NUKED]-";

static const std::string NUKE_CLASS = "org.drftpd.master.commands.nuke.metadata.NukeData";
static const std::string USER_CLASS = "org.drftpd.master.commands.nuke.metadata.NukeUserData";
static const std::string APPROVE_CLASS = "org.drftpd.master.commands.approve.metadata.Approve";
static constexpr size_t LOG_SIZE = 200;

// ---- as 5.0 stores them ----

Nuke Nuke::fromJson(const Json &json) {
    Nuke nuke;
    nuke.user = json.string("_user");
    nuke.path = json.string("_path");
    nuke.reason = json.string("_reason");
    for (const auto &[name, bytes] : json.at("_nukees").members()) {
        if (name[0] != '@') {
            nuke.bytes[name] = bytes.number();
        }
    }
    nuke.multiplier = int(json.at("_multiplier").number());
    nuke.amount = json.at("_amount").number();
    nuke.size = json.at("_size").number();
    nuke.time = json.at("_time").number();
    return nuke;
}

Json Nuke::toJson() const {
    Json json = Json::object(NUKE_CLASS), users = Json::object("java.util.HashMap");
    for (const auto &[name, count] : bytes) {
        users.set(name, count);
    }
    json.set("_user", user);
    json.set("_path", path);
    json.set("_reason", reason);
    json.set("_nukees", users);
    json.set("_multiplier", int64_t(multiplier));
    json.set("_amount", amount);
    json.set("_size", size);
    json.set("_time", time);
    return json;
}

Nukes::Nukes(Master &master, const std::string &userdata) : _master(master), _file(userdata + "/nukebeans.json") {
    if (access(_file.c_str(), F_OK) != 0) {
        return;
    }
    Json json = Json::parse(readFile(_file));
    for (const auto &[path, nuke] : json.members()) {
        if (path[0] == '/') {
            _nukes.push_back(Nuke::fromJson(nuke));
        }
    }
}

void Nukes::save() {
    Json json = Json::object("org.apache.commons.collections4.map.LRUMap");
    for (const Nuke &nuke : _nukes) {
        json.set(nuke.path, nuke.toJson());
    }
    try {
        replaceFile(_file, json.print());
    } catch (const std::runtime_error &e) {
        logError(std::string("The nukes can not be saved: ") + e.what());
    }
}

// ---- the log ----

std::optional<Nuke> Nukes::find(const std::string &path) const {
    std::lock_guard lock(_mutex);
    auto it = std::find_if(_nukes.begin(), _nukes.end(), [&](const Nuke &nuke) { return nuke.path == path; });
    return it == _nukes.end() ? std::nullopt : std::optional(*it);
}

std::vector<Nuke> Nukes::all() const {
    std::lock_guard lock(_mutex);
    return _nukes;
}

bool Nukes::forget(const std::string &path) {
    std::lock_guard lock(_mutex);
    if (!std::erase_if(_nukes, [&](const Nuke &nuke) { return nuke.path == path; })) {
        return false;
    }
    save();
    return true;
}

int Nukes::clean() {
    int count = 0;
    for (const Nuke &nuke : all()) {
        std::optional<Entry> entry = _master.vfs.find(withPrefix(nuke.path));
        count += !entry && forget(nuke.path);
    }
    return count;
}

// ---- nuking ----

int64_t Nukes::amount(int64_t bytes, double ratio, int multiplier) {
    return ratio == 0 || multiplier == 0 ? 0
            : int64_t(double(bytes) * double(float(ratio)) + double(bytes) * (multiplier - 1));
}

std::string Nukes::withPrefix(const std::string &path) {
    size_t start = path.rfind('/') + 1; // 0 when there is none
    return path.compare(start, PREFIX.size(), PREFIX) == 0 ? path : path.substr(0, start) + PREFIX + path.substr(start);
}

std::string Nukes::withoutPrefix(const std::string &path) {
    std::string name = nameOf(path);
    return name.starts_with(PREFIX) ? joinPath(parentOf(path), name.substr(PREFIX.size())) : path;
}

/** Takes credits for the bytes, or gives them back; what it was for each user, and in all. */
static int64_t settle(Master &master, const Nuke &nuke, int sign) {
    int64_t total = 0;
    for (const auto &[name, bytes] : nuke.bytes) {
        bool exists = master.accounts.update(name, [&, bytes = bytes](User &user) {
            int64_t amount = Nukes::amount(bytes, user.ratio(), nuke.multiplier);
            total += amount;
            user.credits -= sign * amount;
            for (int64_t &uploaded : user.uploaded.bytes) {
                uploaded -= sign * bytes;
            }
            auto number = [&](const char *key) {
                const Json *value = user.data.find(USER_CLASS, key);
                return value ? value->number() : 0;
            };
            user.data.set(USER_CLASS, "nuked", Json::boxed("int", std::to_string(number("nuked") + sign)));
            user.data.set(USER_CLASS, "nukedBytes", number("nukedBytes") + sign * amount);
            if (sign > 0) {
                user.data.set(USER_CLASS, "lastNuked", nowMillis());
            }
        });
        if (!exists) {
            logWarn("The credits of " + name + " stay as they are, there is no such user");
        }
    }
    return total;
}

Nuke Nukes::nuke(const std::string &directory, int multiplier, const std::string &reason, const std::string &user) {
    std::lock_guard lock(_nuking);
    if (std::optional<Nuke> before = find(withoutPrefix(directory))) {
        throw NukeError(before->path + " already nuked for '" + before->reason + "'");
    }
    Nuke nuke;
    try {
        Entry entry = _master.vfs.get(directory);
        if (entry.path == "/") {
            throw NukeError("The root directory can not be nuked");
        }
        nuke = {user, entry.path, reason, {}, multiplier, 0, 0, nowMillis()};
        _master.vfs.abortTransfers(entry.path, "The directory is being nuked");
        _master.files.walk(entry, [&](const Entry &file) {
            if (file.isFile()) {
                nuke.bytes[file.user] += file.size;
                nuke.size += file.size;
            }
        });
        _master.files.moveOrMerge(entry, withPrefix(entry.path));
    } catch (const VfsError &e) {
        throw NukeError(e.what());
    }
    nuke.amount = settle(_master, nuke, 1);
    {
        std::lock_guard logLock(_mutex);
        _nukes.push_back(nuke);
        if (_nukes.size() > LOG_SIZE) {
            _nukes.erase(_nukes.begin());
        }
        save();
    }
    try {
        _master.vfs.setMetadata(withPrefix(nuke.path), NUKE_CLASS, "nuke",
                                nuke.toJson());
    } catch (const VfsError &e) {
        logWarn(std::string("The nuke is only in the log: ") + e.what());
    }
    announce("nuke", nuke, user);
    return nuke;
}

Nuke Nukes::unnuke(const std::string &directory, const std::string &reason, const std::string &user) {
    std::lock_guard lock(_nuking);
    try {
        Entry entry = _master.vfs.get(directory);
        std::string path = withoutPrefix(entry.path);
        std::optional<Nuke> nuke;
        if (std::optional<Json> json = _master.vfs.metadata(entry.path, NUKE_CLASS, "nuke")) {
            nuke = Nuke::fromJson(*json);
        } else if (!(nuke = find(path))) {
            throw NukeError("Unable to unnuke, dir is not nuked.");
        }
        if (_master.vfs.find(path)) {
            throw NukeError("Error renaming nuke, target dir already exist");
        }
        _master.vfs.abortTransfers(entry.path, "The directory is being unnuked");
        _master.files.move(entry, path);
        settle(_master, *nuke, -1);
        forget(path);
        _master.vfs.setMetadata(path, NUKE_CLASS, "nuke", std::nullopt);
        nuke->reason = reason;
        nuke->time = nowMillis();
        announce("unnuke", *nuke, user);
        return *nuke;
    } catch (const VfsError &e) {
        throw NukeError(e.what());
    }
}

/** Everything in one line: the directory, and then each uploader. */
void Nukes::announce(const std::string &type, const Nuke &nuke, const std::string &user) const {
    std::vector<Values> uploaders;
    for (const auto &[name, bytes] : nuke.bytes) {
        if (std::optional<User> uploader = _master.accounts.user(name)) {
            uploaders.push_back({{"user", name}, {"group", uploader->group},
                    {"nukedamount", formatBytes(amount(bytes, uploader->ratio(), nuke.multiplier))}});
        }
    }
    _master.announce(type, nuke.path, [=](Announcer &to) {
        std::string text = to.format(type, {{"section", to.section}, {"sectioncolor", to.sectionColor},
                {"dir", nameOf(nuke.path)}, {"path", nuke.path}, {"user", user},
                {"relpath", to.path},
                {"multiplier", std::to_string(nuke.multiplier)}, {"nukedamount", formatBytes(nuke.amount)},
                {"reason", nuke.reason}, {"size", formatBytes(nuke.size)}});
        for (const Values &uploader : uploaders) {
            text += to.format(type + ".nukees", uploader);
        }
        to.say(text);
    });
}

std::optional<Entry> Nukes::reasonEntry(const std::string &directory) const {
    std::optional<Json> json = _master.vfs.metadata(directory, NUKE_CLASS, "nuke");
    if (!json) {
        return std::nullopt;
    }
    Nuke nuke = Nuke::fromJson(*json);
    Entry entry;
    entry.type = Entry::Directory;
    entry.name = _master.theme()->format("nuke.reason", {{"reason", nuke.reason}, {"nuker", nuke.user},
            {"amount", formatBytes(nuke.amount)}, {"multiplier", std::to_string(nuke.multiplier)}});
    entry.user = entry.group = "drftpd";
    entry.lastModified = _master.vfs.get(directory).lastModified;
    return entry;
}

bool Nukes::isApproved(const std::string &directory) const {
    std::optional<Json> value = _master.vfs.metadata(directory, APPROVE_CLASS, "approve");
    return value && value->isTrue();
}

void Nukes::setApproved(const std::string &directory, bool approved) {
    _master.vfs.setMetadata(directory, APPROVE_CLASS, "approve", approved ? std::optional(Json(true)) : std::nullopt);
}

// ---- the commands ----

namespace {

/** The directories with this name that the user may see, the newest first. */
std::vector<Entry> findDirectories(Call &call, const std::string &name) {
    std::vector<Entry> entries = call.master.vfs.named(name);
    User user = call.account();
    std::erase_if(entries, [&](const Entry &e) {
        return !e.isDirectory() || call.master.files.isHidden(user, e.path, true);
    });
    std::sort(entries.begin(), entries.end(), [](const Entry &a, const Entry &b) {
        return a.lastModified != b.lastModified ? a.lastModified > b.lastModified : a.path < b.path;
    });
    return entries;
}

Values valuesOf(const Entry &entry) {
    return {{"name", entry.name}, {"path", entry.path}, {"owner", entry.user}, {"group", entry.group},
            {"size", formatBytes(entry.size)}};
}

/**
 * The path of a directory given by name: below the current one, or in the root anywhere on the site if the command
 * is configured to search. Texts with the prefix answer when there is none, or more than one.
 */
std::string directoryNamed(Call &call, const std::string &name, const std::string &prefix, std::optional<Reply> &answer) {
    std::string current = call.session.directory();
    if (name[0] == '/' || current != "/" || !equalsIgnoreCase(call.setting("search", "true"), "true")) {
        return resolvePath(current, name);
    }
    std::vector<Entry> entries = findDirectories(call, name);
    if (entries.size() == 1) {
        return entries[0].path;
    }
    if (entries.empty()) {
        answer = Reply(550, call.session.text(prefix + ".search.empty", {{"searchstr", name}}));
        return "";
    }
    answer = Reply(200, "");
    for (const Entry &entry : entries) {
        answer->add(call.session.text(prefix + ".search.item", valuesOf(entry)));
    }
    answer->add(call.session.text(prefix + ".search.end"));
    return "";
}

/** The rest after the first words, without the spaces around it. */
std::string restAfter(const std::string &text, int words) {
    size_t pos = 0;
    for (int i = 0; i < words && pos != std::string::npos; i++) {
        pos = text.find_first_not_of(" \t", pos);
        pos = pos == std::string::npos ? pos : text.find_first_of(" \t", pos);
    }
    return pos == std::string::npos ? "" : trim(text.substr(pos));
}

void addResult(Call &call, Reply &reply, const std::string &key, const Nuke &nuke, const std::string &path) {
    std::optional<Section> section = call.master.sections()->of(path);
    std::string relative = section && section->path != "/" && path.starts_with(section->path + "/")
            ? path.substr(section->path.size() + 1) : path;
    reply.add(call.session.text(key, {{"section", section ? section->name : ""},
            {"sectioncolor", section ? section->color : "15"}, {"dir", nameOf(path)}, {"path", path}, {"relpath", relative},
            {"multiplier", std::to_string(nuke.multiplier)}, {"nukedamount", formatBytes(nuke.amount)},
            {"reason", nuke.reason}, {"size", formatBytes(nuke.size)}}));
    for (const auto &[name, bytes] : nuke.bytes) {
        if (std::optional<User> user = call.master.accounts.user(name); user && !user->isDeleted()) {
            Values values = Session::values(user);
            values["nukedamount"] = formatBytes(Nukes::amount(bytes, user->ratio(), nuke.multiplier));
            reply.add(call.session.text(key + ".nukees", values));
        }
    }
}

Reply siteNuke(Call &call) {
    std::vector<std::string> words = call.words();
    if (words.empty()) {
        throw ImproperUsage();
    }
    std::optional<Reply> answer;
    std::string path = directoryNamed(call, words[0], "nuke", answer);
    if (answer) {
        return *answer;
    }
    Entry directory;
    try {
        directory = call.master.files.follow(call.account(), path);
    } catch (const VfsError &) {
        return replies::unavailable();
    }
    if (!directory.isDirectory()) {
        return {550, path + " is not a directory"};
    }
    if (words.size() < 2) {
        throw ImproperUsage();
    }
    int64_t multiplier = -1;
    try {
        multiplier = parseLong(words[1]);
    } catch (const std::invalid_argument &) {
    }
    if (multiplier < 0 || multiplier > INT32_MAX) {
        return {501, "Invalid multiplier: " + words[1] + ", expected a number, 0 or greater"};
    }
    try {
        Nuke nuke = call.master.nukes.nuke(directory.path, int(multiplier), restAfter(call.argument, 2), call.user);
        Reply reply(200, "Nuke succeeded");
        addResult(call, reply, "nuke", nuke, nuke.path);
        return reply;
    } catch (const NukeError &e) {
        return {500, std::string("Nuke failed: ") + e.what()};
    }
}

Reply siteUnnuke(Call &call) {
    std::vector<std::string> words = call.words();
    if (words.empty()) {
        throw ImproperUsage();
    }
    std::optional<Reply> answer;
    std::string path = directoryNamed(call, Nukes::withPrefix(words[0]), "unnuke", answer);
    if (answer) {
        return *answer;
    }
    path = Nukes::withPrefix(path);
    std::string before = Nukes::withoutPrefix(path);
    try {
        if (!call.master.files.get(call.account(), path).isDirectory()) {
            return {550, path + " is not a directory"};
        }
    } catch (const VfsError &) {
        return call.master.nukes.forget(before)
                ? Reply(200, path + " doesnt exist, removed nuke from nukelog.")
                : Reply(500, path + " doesnt exist and no nukelog for this path was found.");
    }
    try {
        Nuke nuke = call.master.nukes.unnuke(path, restAfter(call.argument, 1), call.user);
        Reply reply(200, "Unnuke succeeded");
        addResult(call, reply, "unnuke", nuke, before);
        return reply;
    } catch (const NukeError &e) {
        return {500, std::string("Unnuke failed: ") + e.what()};
    }
}

Reply siteNukes(Call &call) {
    std::optional<Section> section = call.master.sections()->named(call.argument, call.master.vfs);
    if (!call.argument.empty() && !section) {
        return {501, "Invalid section!"};
    }
    std::vector<Nuke> nukes = call.master.nukes.all();
    Reply reply = replies::ok();
    if (nukes.empty()) {
        return reply.add(call.session.text("nukes.empty"));
    }
    for (const Nuke &nuke : nukes) {
        if (section && !(nuke.path + "/").starts_with(section->path == "/" ? "/" : section->path + "/")) {
            continue;
        }
        if (call.master.files.isHidden(call.account(), nuke.path, true)) {
            continue;
        }
        reply.add(call.session.text("nukes", {{"path", nuke.path}, {"multiplier", std::to_string(nuke.multiplier)},
                {"usersnuked", std::to_string(nuke.bytes.size())}, {"size", std::to_string(nuke.size)},
                {"reason", nuke.reason}, {"amount", std::to_string(nuke.amount)}, {"nuker", nuke.user}}));
    }
    if (reply.lines.empty()) {
        reply.add(call.session.text("nukes.empty.section", {{"section", section ? section->name : ""},
                                                            {"sectioncolor", section ? section->color : "15"}}));
    }
    return reply;
}

Reply siteNukesClean(Call &call) {
    Reply reply = replies::ok();
    if (call.master.nukes.all().empty()) {
        return reply.add("Nukelog empty.");
    }
    int count = call.master.nukes.clean();
    return reply.add(count == 0 ? "No entries to delete from nukelog."
                                : "Removed " + std::to_string(count) + " invalid entries from the nukelog.");
}

Reply approve(Call &call, bool approves) {
    std::string path = call.argument;
    if (path.starts_with("-r ")) {
        approves = false;
        path = trim(path.substr(3));
    }
    if (path.empty()) {
        path = call.session.directory();
    } else if (path[0] != '/') {
        std::vector<Entry> entries = findDirectories(call, path);
        if (entries.empty()) {
            return {550, call.session.text("approve.search.empty", {{"searchstr", path}})};
        }
        if (entries.size() > 1) {
            Reply reply(200, "");
            reply.add(call.session.text("approve.search.start", {{"searchstr", path}}));
            for (size_t i = 0; i < entries.size(); i++) {
                Values values = valuesOf(entries[i]);
                values["num"] = std::to_string(i + 1);
                reply.add(call.session.text("approve.search.item", values));
            }
            return reply.add(call.session.text("approve.search.end", {{"searchstr", path}}));
        }
        path = entries[0].path;
    }
    std::optional<Entry> entry;
    try {
        entry = call.master.files.get(call.account(), path);
    } catch (const VfsError &) {
        return {500, call.session.text("approve.error.path", {{"path", path}})};
    }
    if (!entry->isDirectory() || entry->path == "/") {
        return {500, "Cannot Approve Directory"};
    }
    const char *text = !approves ? "approve.remove"
            : call.master.nukes.isApproved(entry->path) ? "approve.approved" : "approve.success";
    call.master.nukes.setApproved(entry->path, approves);
    return {200, call.session.text(text, {{"path", entry->path}})};
}

} // namespace

void addNukeCommands(Commands &commands) {
    commands.add("Nuke.doSITE_NUKE", siteNuke);
    commands.add("Nuke.doSITE_UNNUKE", siteUnnuke);
    commands.add("Nuke.doSITE_NUKES", siteNukes);
    commands.add("Nuke.doSITE_NUKESCLEAN", siteNukesClean);
    commands.add("ApproveCommands.doSITE_APPROVE", [](Call &call) { return approve(call, true); });
    commands.add("ApproveCommands.doSITE_REMAPPROVE", [](Call &call) { return approve(call, false); });
    for (const char *name : {"MKD", "RNTO"}) {
        commands.before(name, 1000, [](Call &call) -> std::optional<Reply> {
            std::optional<Nuke> nuke = call.argument.empty() ? std::nullopt
                    : call.master.nukes.find(resolvePath(call.session.directory(), call.argument));
            return nuke ? std::optional(Reply(530, "Access denied - " + nuke->path + " already nuked for '"
                                                           + nuke->reason + "'"))
                        : std::nullopt;
        });
    }
}

} // namespace drftpd
