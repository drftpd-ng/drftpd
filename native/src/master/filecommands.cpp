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
#include "master.h"

#include <ctime>
#include <utility>

/** The commands that look at files and directories, and change them. */
namespace drftpd {

namespace {

/** Runs the command, and turns what goes wrong into the usual replies. */
Commands::Handler guarded(std::function<Reply(Call &)> command) {
    return [command = std::move(command)](Call &call) -> std::optional<Reply> {
        try {
            return command(call);
        } catch (const AccessDenied &e) {
            return replies::denied(e.reason);
        } catch (const VfsError &e) {
            return e.kind == VfsError::Exists ? replies::exists() : replies::unavailable();
        }
    };
}

std::string pathOf(const Call &call, const std::string &name) {
    return resolvePath(call.session.directory(), name);
}

void publish(Call &call, plugin::Event::Type type, const std::string &path) {
    plugin::Event event{type};
    event.user = call.user;
    event.path = path;
    call.master.publish(event);
}

/** For IRC, with the user who did it. */
void announce(Call &call, const std::string &type, const std::string &path) {
    if (std::optional<User> user = call.master.accounts.user(call.user)) {
        call.master.announce(type, path, {{"user", user->name}, {"group", user->group}});
    }
}

std::string fileStamp(int64_t millis, bool utc) {
    char fraction[8];
    snprintf(fraction, sizeof fraction, ".%03d", int(millis % 1000));
    return formatTime(millis, "%Y%m%d%H%M%S", utc) + fraction;
}

Reply changeDirectory(Call &call, const std::string &path) {
    call.session.changeDirectory(path);
    Reply reply(250, "Directory changed to " + path);
    for (const std::string &text : call.master.permissions()->messages(call.account(), call.master.accounts, path)) {
        reply.add(text);
    }
    return reply;
}

Reply cwd(Call &call) {
    if (call.argument.empty()) {
        return replies::syntaxError();
    }
    try {
        std::string start = call.session.directory();
        Entry entry = call.master.files.follow(call.account(),
                                               resolvePath(call.master.vfs.find(start) ? start : "/", call.argument));
        if (!entry.isDirectory()) {
            return {550, call.argument + ": is not a directory"};
        }
        return changeDirectory(call, entry.path);
    } catch (const VfsError &e) {
        return {550, e.what()};
    }
}

Reply cdup(Call &call) {
    std::string directory = call.session.directory();
    if (directory == "/") {
        return {250, "Directory remains /"};
    }
    call.session.changeDirectory(parentOf(directory));
    return {250, "Directory changed to " + parentOf(directory)};
}

Reply pwd(Call &call) {
    return {257, "\"" + call.session.directory() + "\" is current directory"};
}

} // namespace

bool revokeUpload(Master &master, const Entry &file) {
    std::optional<User> owner = master.accounts.user(file.user);
    if (!owner || owner->isDeleted()) {
        return false;
    }
    auto permissions = master.permissions();
    std::string directory = parentOf(file.path);
    int64_t credits = int64_t(permissions->creditGain(*owner, master.accounts, directory) * double(file.size));
    bool counts = !permissions->checkPath("nostatsup", &*owner, master.accounts, directory);
    time_t now = time(nullptr);
    tm day{};
    localtime_r(&now, &day);
    day.tm_hour = day.tm_min = day.tm_sec = 0;
    day.tm_isdst = -1;
    tm week = day, month = day;
    week.tm_mday -= master.weekStartsOnMonday() ? (day.tm_wday + 6) % 7 : day.tm_wday;
    month.tm_mday = 1;
    master.accounts.update(owner->name, [&](User &user) {
        user.credits -= credits;
        if (!counts) {
            return;
        }
        user.uploaded.remove(TransferCounts::All, file.size, file.transferTime);
        for (auto [period, start] : {std::pair(TransferCounts::Day, day), {TransferCounts::Week, week},
                                     {TransferCounts::Month, month}}) {
            if (file.lastModified >= int64_t(mktime(&start)) * 1000) {
                user.uploaded.remove(period, file.size, file.transferTime);
            }
        }
    });
    return true;
}

namespace {

Reply dele(Call &call) {
    if (call.argument.empty()) {
        return replies::syntaxError();
    }
    User user = call.account();
    Reply reply(250, "Requested file action okay, completed.");
    try {
        Entry entry = call.master.files.get(user, pathOf(call, call.argument));
        if (entry.isDirectory() && !call.master.vfs.list(entry.path).empty()) {
            return {550, entry.path + ": Directory not empty"};
        }
        call.master.files.checkDelete(user, entry);
        call.master.files.remove(entry);
        call.removed = {entry};
        if (entry.isFile() && !revokeUpload(call.master, entry)) {
            reply.add("User " + entry.user + " does not exist, cannot remove credits on deletion");
        }
        publish(call, entry.isDirectory() ? plugin::Event::DirectoryRemoved : plugin::Event::FileRemoved, entry.path);
        if (entry.isDirectory()) {
            announce(call, "rmdir", entry.path);
        }
    } catch (const VfsError &e) {
        return {550, e.what()};
    }
    return reply;
}

Reply mdtm(Call &call) {
    if (call.argument.empty()) {
        return replies::syntaxError();
    }
    return {213, fileStamp(call.master.files.get(call.account(), pathOf(call, call.argument)).lastModified, false)};
}

Reply size(Call &call) {
    if (call.argument.empty()) {
        return replies::syntaxError();
    }
    return {213, std::to_string(call.master.files.get(call.account(), pathOf(call, call.argument)).size)};
}

Reply mkd(Call &call) {
    if (call.argument.empty()) {
        return replies::syntaxError();
    }
    std::string argument = call.argument;
    while (!argument.empty() && argument.back() == '/') {
        argument.pop_back();
    }
    std::string name = nameOf("/" + argument), path = pathOf(call, argument);
    if (!isLegalName(name)) {
        return replies::badName();
    }
    User user = call.account();
    try {
        path = joinPath(call.master.files.follow(user, parentOf(path)).path, name);
        call.master.files.makeDirectory(user, path);
    } catch (const VfsError &e) {
        return e.kind == VfsError::Exists ? Reply(550, "directory " + name + " already exists")
                : Reply(550, "Parent directory does not exist");
    }
    publish(call, plugin::Event::DirectoryCreated, path);
    announce(call, "mkdir", path);
    return {257, "\"" + path + "\" created."};
}

Reply rnfr(Call &call) {
    if (call.argument.empty()) {
        return replies::syntaxError();
    }
    call.session.renameFrom = call.master.files.get(call.account(), pathOf(call, call.argument)).path;
    return {350, "File exists, ready for destination name"};
}

/** To a directory that exists: moves it there and keeps the name. */
Reply rnto(Call &call) {
    if (call.argument.empty()) {
        return replies::syntaxError();
    }
    if (call.session.renameFrom.empty()) {
        return replies::badSequence();
    }
    const Files &files = call.master.files;
    User user = call.account();
    Entry from = files.get(user, std::exchange(call.session.renameFrom, ""));
    std::string wanted = pathOf(call, call.argument), name = nameOf(wanted);
    std::string directory = files.follow(user, parentOf(wanted)).path;
    std::string to = joinPath(directory, name);
    std::optional<Entry> existing = call.master.vfs.find(wanted);
    if (existing) {
        existing = files.get(user, wanted); // not when it is hidden
    }
    if (wanted == "/") {
        to = joinPath("/", from.name);
    } else if (existing && existing->path != from.path) {
        try {
            Entry target = existing->isLink() ? files.follow(user, wanted) : *existing;
            if (!target.isDirectory()) {
                return replies::exists();
            }
            // a directory that only gets other upper and lower case letters elsewhere
            to = from.isDirectory() && equalsIgnoreCase(from.name, name) ? to : joinPath(target.path, from.name);
        } catch (const VfsError &) {
            return replies::exists();
        }
    }
    if (nameOf(to) != from.name && !isLegalName(nameOf(to))) {
        return replies::badName();
    }
    Reply done(250, call.name + " command successful.");
    if (to == from.path) {
        return from.isDirectory() ? replies::exists() : done;
    }
    files.rename(user, from, to);
    plugin::Event event{plugin::Event::Renamed};
    event.user = call.user;
    event.oldPath = from.path;
    event.path = to;
    call.master.publish(event);
    return done;
}

Reply xcrc(Call &call) {
    std::vector<std::string> words = call.words();
    if (words.empty()) {
        return replies::syntaxError();
    }
    Entry file = call.master.files.follow(call.account(), pathOf(call, words[0]));
    if (!file.isFile() || (words.size() > 1
            && (words.size() < 3 || words[1] != "0" || words[2] != std::to_string(file.size)))) {
        return replies::badParameter();
    }
    int64_t checksum = file.checksum;
    if (checksum == 0 && file.size > 0) {
        for (const SlavePtr &slave : call.master.slaves.available(file.slaves)) {
            try {
                checksum = slave->checksum(file.path);
                call.master.vfs.setChecksum(file.path, checksum);
                break;
            } catch (const std::exception &e) {
                logWarn("No checksum of " + file.path + " from " + slave->name() + ": " + e.what());
            }
        }
        if (checksum == 0) {
            return {550, "No slave has the file available"};
        }
    }
    return {250, "XCRC Successful. " + formatChecksum(checksum)};
}

// ---- SITE ----

Reply siteChown(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    bool recursive = equalsIgnoreCase(words[0], "-r");
    if (words.size() < (recursive ? 3u : 2u)) {
        throw ImproperUsage();
    }
    std::string owner = words[recursive], group;
    if (size_t colon = owner.find(':'); colon != std::string::npos) {
        group = owner.substr(colon + 1);
        owner.resize(colon);
    }
    User user = call.account();
    Reply reply = replies::ok();
    for (size_t i = recursive ? 2 : 1; i < words.size(); i++) {
        try {
            Entry entry = call.master.files.get(user, pathOf(call, words[i]));
            auto change = [&](const Entry &e) {
                if (!call.master.files.isHidden(user, e.path, e.isDirectory())) {
                    call.master.vfs.setOwner(e.path, owner, group);
                }
            };
            recursive ? call.master.files.walk(entry, change) : change(entry);
        } catch (const VfsError &e) {
            reply.add(e.what());
        }
    }
    return reply;
}

Reply siteLink(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    if (words.size() != 2) {
        return replies::syntaxError();
    }
    if (!isLegalName(words[1])) {
        return replies::badName();
    }
    call.master.files.makeLink(call.account(), joinPath(call.session.directory(), words[1]), words[0]);
    return replies::ok();
}

Reply siteWipe(Call &call) {
    std::string name = call.argument;
    bool recursive = name.rfind("-r ", 0) == 0;
    name = recursive ? trim(name.substr(3)) : name;
    if (name.empty()) {
        return replies::syntaxError();
    }
    const Files &files = call.master.files;
    User user = call.account();
    try {
        Entry entry = files.get(user, pathOf(call, name));
        std::vector<Entry> victims{entry};
        if (entry.isLink()) { // together with what it leads to
            files.checkDelete(user, entry);
            try {
                victims.insert(victims.begin(), call.master.vfs.follow(entry.path));
            } catch (const VfsError &) {
            }
        }
        for (const Entry &victim : victims) {
            if (victim.isDirectory() && !recursive && !call.master.vfs.list(victim.path).empty()) {
                return {550, "Can't wipe, directory not empty"};
            }
            files.checkWipe(user, victim);
            files.checkDelete(user, victim);
        }
        for (const Entry &victim : victims) {
            files.remove(victim);
            call.removed.push_back(victim);
            publish(call, victim.isDirectory() ? plugin::Event::DirectoryRemoved : plugin::Event::FileRemoved,
                    victim.path);
            if (victim.isDirectory()) {
                announce(call, "wipe", victim.path);
            }
        }
    } catch (const AccessDenied &e) {
        return replies::denied(e.reason, 550);
    }
    return replies::ok();
}

/** <release> <section> */
Reply sitePre(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    if (words.size() != 2) {
        return replies::syntaxError();
    }
    Master &master = call.master;
    std::optional<Section> section = master.sections()->named(words[1], master.vfs);
    if (!section) {
        return {500, "Invalid section, see SITE SECTIONS for a list of available sections"};
    }
    User user = call.account();
    Entry release = master.files.get(user, pathOf(call, words[0]));
    if (!release.isDirectory()) {
        return replies::unavailable();
    }
    if (!master.permissions()->checkPath("pre", &user, master.accounts, release.path)) {
        return replies::denied();
    }
    std::string to = joinPath(section->current, release.name);
    if (master.vfs.find(to)) {
        return {500, "Directory already exist in target section"};
    }
    try {
        master.files.move(release, to);
    } catch (const VfsError &e) {
        return {500, e.what()};
    }
    call.released = to;

    // Everybody gets the credits for the files, and then the release belongs to nobody
    std::map<std::string, int64_t> bytes;
    auto config = master.config();
    std::string owner = config->get("default.pre.user", "drftpd"), group = config->get("default.pre.group", "drftpd");
    int64_t now = nowMillis();
    std::vector<Entry> entries;
    master.files.walk(master.vfs.get(to), [&](const Entry &entry) { entries.push_back(entry); });
    for (const Entry &entry : entries) {
        try {
            if (entry.isFile()) {
                bytes[entry.user] += entry.size;
            }
            master.vfs.setOwner(entry.path, owner, group);
            master.vfs.setLastModified(entry.path, now);
            if (entry.isDirectory()) {
                master.vfs.setCreated(entry.path, now);
            }
        } catch (const VfsError &) { // somebody has deleted it
        }
    }
    size_t dash = release.name.rfind('-');
    master.announce("pre", to, {{"name", release.name}, {"section", section->name}, {"sectioncolor", section->color},
            {"grpname", dash == std::string::npos ? "NoGroup" : release.name.substr(dash + 1)},
            {"files", std::to_string(std::count_if(entries.begin(), entries.end(), [](const Entry &e) {
                return e.isFile();
            }))}, {"bytes", formatBytes(release.size)}});
    Reply reply(250, call.name + " command successful.");
    for (const auto &[name, size] : bytes) {
        int64_t credits = 0;
        if (master.accounts.user(name)) {
            master.accounts.update(name, [&, size = size](User &u) {
                credits = int64_t(double(size) * u.ratio());
                u.credits += credits;
            });
            reply.add("Awarded " + formatBytes(credits) + " to " + name);
        }
    }
    return reply;
}

Reply siteFixCounts(Call &call) {
    int wrong = call.master.vfs.repair(call.session.directory());
    return replies::ok().add("Corrected " + std::to_string(wrong) + (wrong == 1 ? " directory" : " directories"));
}

} // namespace

void addFileCommands(Commands &commands) {
    const std::pair<const char *, Reply (*)(Call &)> all[] = {{"CWD", cwd}, {"CDUP", cdup}, {"PWD", pwd},
            {"DELE", dele}, {"RMD", dele}, {"MDTM", mdtm}, {"SIZE", size}, {"MKD", mkd}, {"RNFR", rnfr},
            {"RNTO", rnto}, {"XCRC", xcrc}, {"SITE_CHOWN", siteChown}, {"SITE_LINK", siteLink},
            {"SITE_WIPE", siteWipe}, {"SITE_FIXSIZE", siteFixCounts}, {"SITE_FIXSLAVECOUNT", siteFixCounts}};
    for (const auto &[name, command] : all) {
        commands.add(std::string("Dir.do") + name, guarded(command));
    }
    commands.add("Pre.doSITE_PRE", guarded(sitePre));
}

} // namespace drftpd
