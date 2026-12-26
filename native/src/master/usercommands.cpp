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

#include <algorithm>
#include <cmath>
#include <ctime>

/** The SITE commands for users, groups, credits and connections. */
namespace drftpd {

namespace {

/** Ends a command with this reply. */
struct Refusal {
    Reply reply;
};

Commands::Handler guarded(Reply (*command)(Call &)) {
    return [command](Call &call) -> std::optional<Reply> {
        try {
            return command(call);
        } catch (const Refusal &refusal) {
            return refusal.reply;
        } catch (const InvalidName &e) {
            return Reply(501, e.what());
        } catch (const AccountError &e) {
            return Reply(500, e.what());
        } catch (const std::invalid_argument &e) {
            return Reply(501, e.what());
        }
    };
}

User findUser(Call &call, const std::string &name, bool alsoDeleted = false, int code = 452) {
    std::optional<User> user = call.master.accounts.user(name);
    if (!user) {
        throw Refusal{Reply(code, "No such user found: " + name)};
    }
    if (user->isDeleted() && !alsoDeleted) {
        throw Refusal{Reply(code, name + " is deleted")};
    }
    return *user;
}

Group findGroup(Call &call, const std::string &name, const Reply &otherwise) {
    std::optional<Group> group = call.master.accounts.group(name);
    return group ? *group : throw Refusal{otherwise};
}

std::vector<User> members(Call &call, const std::string &group) {
    std::vector<User> users = call.master.accounts.users();
    std::erase_if(users, [&](const User &u) { return !u.isMemberOf(group); });
    return users;
}

/** Admins may change everybody, group admins those of their group. */
void checkMayChange(Call &call, const User &other) {
    User self = call.account();
    if (!self.isAdmin() && !call.master.accounts.isGroupAdminOf(self, other)) {
        throw Refusal{replies::denied()};
    }
}

void checkIsAdmin(Call &call) {
    if (!call.account().isAdmin()) {
        throw Refusal{replies::denied()};
    }
}

int64_t parseInt(const std::string &text) {
    int64_t number = parseLong(text);
    if (number < INT32_MIN || number > INT32_MAX) {
        throw std::invalid_argument("Not a number that is allowed here: " + text);
    }
    return number;
}

float parseFloat(const std::string &text) {
    size_t end = 0;
    float value = NAN;
    try {
        value = std::stof(text, &end);
    } catch (const std::exception &) {
    }
    if (end != text.size() || !std::isfinite(value)) {
        throw Refusal{replies::syntaxError()};
    }
    return value;
}

int64_t parseAmount(const std::string &text) {
    int64_t bytes;
    try {
        bytes = parseBytes(text);
    } catch (const std::invalid_argument &) {
        throw Refusal{Reply(452, "The string " + text + " cannot be interpreted")};
    }
    if (bytes < 0) {
        throw Refusal{Reply(452, std::to_string(bytes) + " is not a positive number.")};
    }
    return bytes;
}

std::string joined(const std::vector<std::string> &words, size_t from) {
    std::string text;
    for (size_t i = from; i < words.size(); i++) {
        text += (i == from ? "" : " ") + words[i];
    }
    return text;
}

std::vector<std::string> atLeast(Call &call, size_t count) {
    call.required();
    std::vector<std::string> words = call.words();
    return words.size() < count ? throw Refusal{replies::syntaxError()} : words;
}

// ---- users ----

void addMasks(Call &call, Reply &reply, const std::string &name, const std::vector<std::string> &words, size_t from) {
    for (size_t i = from; i < words.size(); i++) {
        std::string text = words[i];
        std::erase(text, ','); // of a list that was pasted
        HostMask mask = HostMask::parse(text);
        bool isNew = false;
        call.master.accounts.update(name, [&](User &user) {
            isNew = std::find(user.masks.begin(), user.masks.end(), mask) == user.masks.end();
            if (isNew) {
                user.masks.push_back(mask);
            }
        });
        reply.add(call.session.text(isNew ? "addip.success" : "addip.dupe", {{"targetuser", name}, {"mask", text}}));
    }
}

Reply addIp(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    if (words.size() < 2) {
        return {501, call.session.text("addip.specify")};
    }
    User user = findUser(call, words[0]);
    checkMayChange(call, user);
    Reply reply = replies::ok();
    addMasks(call, reply, user.name, words, 1);
    call.master.accounts.flush();
    return reply;
}

Reply deleteIp(Call &call) {
    std::vector<std::string> words = atLeast(call, 2);
    User user = findUser(call, words[0]);
    checkMayChange(call, user);
    Reply reply = replies::ok();
    for (size_t i = 1; i < words.size(); i++) {
        std::string text = words[i];
        std::erase(text, ',');
        size_t removed = 0;
        call.master.accounts.update(user.name, [&](User &u) { removed = std::erase(u.masks, HostMask::parse(text)); });
        reply.add(removed ? "Removed " + text : "Mask " + text + " not found");
    }
    call.master.accounts.flush();
    return reply;
}

Reply createUser(Call &call, bool withGroup) {
    call.required();
    std::vector<std::string> words = call.words();
    Accounts &accounts = call.master.accounts;
    User self = call.account();
    bool isGroupAdmin = accounts.isGroupAdmin(self);
    if (!isGroupAdmin && !self.isAdmin()) {
        return replies::denied();
    }
    Properties defaults = Properties::loadConfig("defaultuser.conf");
    std::string groupName = withGroup ? words[0] : isGroupAdmin ? self.group : defaults.get("group", "NoGroup");
    Group group = findGroup(call, groupName, {500, withGroup ? "Group does not exist"
                                                             : "Defaultuser group does not exist"});
    if (isGroupAdmin) {
        if (!group.isAdmin(self.name)) {
            return replies::denied();
        }
        if (int64_t(members(call, group.name).size()) >= group.number("groupslots")) {
            return {452, call.session.text("adduser.noslots")};
        }
    }
    size_t at = withGroup ? 1 : 0;
    if (words.size() < at + 2) {
        return {501, call.session.text("adduser.missingpass")};
    }
    const std::string &name = words[at];
    auto integer = [&](const char *key, const char *fallback) { return parseInt(defaults.get(key, fallback)); };
    float ratio = parseFloat(defaults.get("ratio", "3.0"));
    int64_t logins = integer("max_logins", "2"), loginsFromIp = integer("max_logins_ip", "2"),
            uploads = integer("max_uploads", "2"), downloads = integer("max_downloads", "2"),
            idleTime = integer("idle_time", "300");
    int64_t credits = parseBytes(defaults.get("credits", "0b")),
            weekly = parseBytes(defaults.get("wkly_allotment", "0")),
            monthly = parseBytes(defaults.get("monthly_allotment", "0"));
    accounts.createUser(name, group.name, words[at + 1]);
    accounts.update(name, [&](User &user) {
        user.setText("comment", "Added by " + self.name);
        user.setText("tagline", defaults.get("tagline", "No tagline set."));
        user.setRatio(ratio);
        user.setInt("maxlogins", logins);
        user.setInt("maxloginsip", loginsFromIp);
        user.setInt("maxsimup", uploads);
        user.setInt("maxsimdn", downloads);
        user.setLong("wkly_allotment", weekly);
        user.setLong("monthly_allotment", monthly);
        user.idleTime = idleTime;
        user.credits = credits;
    });
    logInfo("'" + self.name + "' added the user '" + name + "'");
    Reply reply = replies::ok();
    reply.add(call.session.text("adduser.primgroup", {{"targetuser", name}, {"primgroup", group.name}}));
    reply.add(call.session.text("adduser.success", {{"targetuser", name}}));
    addMasks(call, reply, name, words, at + 2);
    accounts.flush();
    return reply;
}

/** What a group admin may do with the ratio of members: within the limits and leech slots of the group. */
void checkGroupAdminRatio(Call &call, const User &self, const std::vector<User> &users, float ratio) {
    std::map<std::string, std::vector<std::string>> newLeechers; // by group
    for (const User &user : users) {
        std::optional<Group> group;
        for (const Group &g : call.master.accounts.groups()) {
            if (!group && g.isAdmin(self.name) && self.isMemberOf(g.name) && user.isMemberOf(g.name)) {
                group = g;
            }
        }
        if (!group || !call.master.accounts.isGroupAdminOf(self, user)) {
            throw Refusal{replies::denied()};
        }
        if (ratio != 0) {
            double least = group->real("minratio"), most = group->real("maxratio");
            if (ratio < least || ratio > most) {
                throw Refusal{Reply(452, call.session.text("changeratio.invalidratio",
                        {{"minratio", formatFloat(float(least))}, {"maxratio", formatFloat(float(most))}}))};
            }
            continue;
        }
        if (user.ratio() == 0) {
            continue;
        }
        std::vector<User> all = members(call, group->name);
        auto &added = newLeechers[group->name];
        int64_t used = std::count_if(all.begin(), all.end(), [](const User &u) { return u.ratio() == 0; });
        if (used + int64_t(added.size()) >= group->number("leechslots")) {
            throw Refusal{Reply(452, call.session.text("changeratio.nomoreslots"))};
        }
        added.push_back(user.name);
    }
}

/** Adds or removes the certificate that logs a user in. */
void changeCertificate(Call &call, const User &user, const std::string &action, const std::string &text) {
    std::string fingerprint = canonicalFingerprint(text);
    if (fingerprint.empty()) {
        throw Refusal{Reply(501, "Not a SHA-256 fingerprint (64 hex digits)")};
    }
    if (action != "add" && action != "del") {
        throw ImproperUsage();
    }
    std::optional<Refusal> refusal;
    call.master.accounts.update(user.name, [&](User &u) {
        bool isThere = u.hasCertificate(fingerprint);
        if (action == "del" && !isThere) {
            refusal = Refusal{Reply(550, "This certificate is not on the account")};
        } else if (action == "del") {
            u.removeCertificate(fingerprint);
        } else if (isThere) {
            refusal = Refusal{Reply(550, "This certificate is already on the account")};
        } else if (u.certificates().size() >= User::MAX_CERTIFICATES) {
            refusal = Refusal{Reply(550, "An account can hold at most " + std::to_string(User::MAX_CERTIFICATES)
                    + " certificates")};
        } else {
            u.addCertificate(fingerprint);
        }
    });
    if (refusal) {
        throw *refusal;
    }
}

bool isValidHome(std::string path) {
    for (const char *placeholder : {"${user}", "${group}"}) {
        for (size_t at; (at = path.find(placeholder)) != std::string::npos;) {
            path.replace(at, std::string(placeholder).size(), "x");
        }
    }
    while (path.size() > 1 && path.back() == '/') {
        path.pop_back();
    }
    return !path.empty() && path[0] == '/' && path.find("${") == std::string::npos
            && path.find('\\') == std::string::npos && resolvePath("/", path) == path;
}

/** SITE CHANGE for one user: the line for the reply, or nothing. */
std::string changeUser(Call &call, const User &user, const std::string &what, const std::vector<std::string> &values) {
    Accounts &accounts = call.master.accounts;
    std::string all = joined(values, 0);
    auto need = [&](size_t least, size_t most) {
        if (values.size() < least || values.size() > most) {
            throw ImproperUsage();
        }
    };
    auto text = [&](const std::string &key, Values more) {
        more["targetuser"] = user.name;
        return call.session.text(key, std::move(more));
    };
    auto change = [&](const std::function<void(User &)> &f) { accounts.update(user.name, f); };
    if (what == "ratio") {
        need(1, 1);
        float ratio = parseFloat(values[0]);
        change([&](User &u) { u.setRatio(ratio); });
        return text("changeratio.success", {{"newratio", formatFloat(ratio)}});
    }
    if (what == "credits") {
        need(1, 1);
        int64_t credits = parseBytes(values[0]);
        change([&](User &u) { u.credits = credits; });
        return text("changecredits.success", {{"newcredits", formatBytes(credits)}});
    }
    if (what == "comment") {
        change([&](User &u) { u.setText("comment", all); });
        return text("changecomment.success", {{"comment", all}});
    }
    if (what == "idle_time") {
        need(1, 1);
        int64_t seconds = parseInt(values[0]);
        change([&](User &u) { u.idleTime = seconds; });
        return text("changeidletime.success", {{"oldidletime", std::to_string(user.idleTime)},
                                               {"newidletime", std::to_string(seconds)}});
    }
    if (what == "num_logins") {
        need(1, 2);
        int64_t logins = parseInt(values[0]),
                fromIp = values.size() > 1 ? parseInt(values[1]) : user.number("maxloginsip");
        change([&](User &u) {
            u.setInt("maxlogins", logins);
            u.setInt("maxloginsip", fromIp);
        });
        return text("changenumlogins.success", {{"numlogins", std::to_string(logins)},
                                                {"numloginsip", std::to_string(fromIp)}});
    }
    if (what == "max_sim") {
        need(2, 2);
        int64_t down = parseInt(values[0]), up = parseInt(values[1]);
        change([&](User &u) {
            u.setInt("maxsimdn", down);
            u.setInt("maxsimup", up);
        });
        return text("changemaxsim.success", {{"maxdn", std::to_string(down)}, {"maxup", std::to_string(up)}});
    }
    if (what == "group") {
        need(1, 1);
        Group group = findGroup(call, values[0], {550, "Unknown group"});
        change([&](User &u) {
            std::erase(u.groups, group.name);
            u.group = group.name;
        });
        return text("changeprimgroup.success", {{"primgroup", group.name}});
    }
    if (what == "created") {
        need(0, 1);
        int64_t date = values.empty() ? nowMillis() : parseDate(values[0]);
        change([&](User &u) { u.setDate("created", date); });
        return text("changeuser.created.success", {});
    }
    if (what == "wkly_allotment" || what == "monthly_allotment") {
        need(1, 1);
        int64_t bytes = parseBytes(values[0]);
        change([&](User &u) { u.setLong(what, bytes); });
        return "";
    }
    if (what == "tagline") {
        need(1, SIZE_MAX);
        change([&](User &u) { u.setText("tagline", all); });
        return "";
    }
    if (what == "homedir") {
        need(1, SIZE_MAX);
        bool none = equalsIgnoreCase(all, "none");
        if (!none && !isValidHome(all)) {
            throw Refusal{Reply(501, "Invalid home directory, it must be an absolute path without '.' or '..' "
                                     "segments")};
        }
        change([&](User &u) {
            if (none) {
                u.data.remove(User::KEYS, "homedir");
            } else {
                u.setText("homedir", all);
            }
        });
        return "";
    }
    if (what == "cert") {
        need(2, SIZE_MAX);
        changeCertificate(call, user, lowerCase(values[0]), joined(values, 1));
        return "";
    }
    throw ImproperUsage();
}

Reply changeUsers(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    if (words.size() < 2) {
        throw ImproperUsage();
    }
    const std::string &target = words[0];
    std::string what = lowerCase(words[1]);
    User self = call.account();
    if (!self.isAdmin() && (what != "ratio" || !call.master.accounts.isGroupAdmin(self))) {
        return replies::denied();
    }
    std::vector<User> users;
    if (target[0] == '=') {
        users = members(call, findGroup(call, target.substr(1), {550, "Unknown group"}).name);
    } else if (target == "*") {
        users = call.master.accounts.users();
        std::erase_if(users, [](const User &u) { return u.isDeleted(); });
    } else {
        users.push_back(findUser(call, target, true, 550));
    }
    if (what == "cert" && (target == "*" || target[0] == '=')) {
        return {501, "A certificate belongs to one user, name that user"};
    }
    std::vector<std::string> values(words.begin() + 2, words.end());
    if (what == "ratio" && !self.isAdmin()) {
        if (values.size() != 1) {
            throw ImproperUsage();
        }
        checkGroupAdminRatio(call, self, users, parseFloat(values[0]));
    }
    Reply reply = replies::ok();
    for (const User &user : users) {
        std::string line = changeUser(call, user, what, values);
        if (!line.empty()) {
            reply.add(line);
        }
        logInfo("'" + self.name + "' changed " + what + " of '" + user.name + "'");
    }
    call.master.accounts.flush();
    return reply;
}

Reply changePassword(Call &call) {
    std::vector<std::string> words = atLeast(call, 2);
    if (words.size() != 2) {
        return replies::syntaxError();
    }
    User user = findUser(call, words[0]);
    checkMayChange(call, user);
    call.master.accounts.setPassword(user.name, words[1]);
    return replies::ok();
}

Reply changeOwnPassword(Call &call) {
    call.master.accounts.setPassword(call.user, call.required());
    return replies::ok();
}

Reply deleteUser(Call &call, bool forGood) {
    call.required();
    std::vector<std::string> words = call.words();
    User user = findUser(call, words[0]);
    checkMayChange(call, user);
    call.master.accounts.setDeleted(user.name, true);
    if (words.size() > 1) {
        call.master.accounts.update(user.name, [&](User &u) { u.setText("reason", joined(words, 1)); });
    }
    Reply reply = replies::ok();
    reply.add(call.session.text("deluser.success", {{"targetuser", user.name}}));
    if (forGood) {
        call.master.accounts.removeUser(user.name);
        reply.add(call.session.text("purgeuser.success", {{"targetuser", user.name}}));
    }
    logInfo("'" + call.user + "' deleted the user '" + user.name + "'");
    return reply;
}

Reply purge(Call &call) {
    User user = findUser(call, call.required(), true);
    checkMayChange(call, user);
    if (!user.isDeleted()) {
        return {452, "User isn't deleted"};
    }
    call.master.accounts.removeUser(user.name);
    return replies::ok().add(call.session.text("purgeuser.success", {{"targetuser", user.name}}));
}

Reply readd(Call &call) {
    User user = findUser(call, call.required(), true);
    checkMayChange(call, user);
    if (!user.isDeleted()) {
        return {452, "User wasn't deleted"};
    }
    call.master.accounts.setDeleted(user.name, false);
    call.master.accounts.update(user.name, [](User &u) { u.data.remove(User::KEYS, "reason"); });
    return replies::ok();
}

Reply renameUser(Call &call) {
    std::vector<std::string> words = atLeast(call, 2);
    if (words.size() != 2) {
        return replies::syntaxError();
    }
    if (equalsIgnoreCase(words[0], "drftpd")) {
        return replies::denied();
    }
    User user = findUser(call, words[0]);
    call.master.accounts.renameUser(user.name, words[1]);
    for (const auto &session : call.master.sessions()) {
        session->userRenamed(user.name, words[1]);
    }
    return replies::ok();
}

Reply resetStatistics(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    if (words.size() != 2) {
        throw ImproperUsage();
    }
    using C = TransferCounts;
    static const std::map<std::string, std::vector<C::Period>> periods = {{"day", {C::Day}}, {"week", {C::Week}},
            {"month", {C::Month}}, {"all", {C::Day, C::Week, C::Month, C::All}}};
    auto period = periods.find(lowerCase(words[0]));
    if (period == periods.end()) {
        return {501, "Unknown period '" + words[0] + "', use day, week, month or all"};
    }
    std::vector<User> users;
    if (words[1][0] == '=') {
        users = members(call, findGroup(call, words[1].substr(1), {550, "Unknown group"}).name);
    } else {
        users.push_back(findUser(call, words[1], false, 550));
    }
    for (const User &user : users) {
        call.master.accounts.update(user.name, [&](User &u) {
            for (C::Period p : period->second) {
                u.uploaded.reset(p);
                u.downloaded.reset(p);
            }
        });
    }
    logInfo("'" + call.user + "' reset the " + period->first + " statistics of " + words[1]);
    return replies::ok().add("Reset " + period->first + " stats for " + std::to_string(users.size()) + " user"
            + (users.size() == 1 ? "" : "s") + " (" + words[1] + ")"
            + (period->first == "all" ? ", including all-time stats" : "") + ".");
}

Reply seen(Call &call) {
    return {200, "User was last seen: " + formatDate(findUser(call, call.required()).number("lastseen"))};
}

Reply tagline(Call &call) {
    call.required();
    call.master.accounts.update(call.user, [&](User &u) { u.setText("tagline", call.argument); });
    return replies::ok();
}

Reply debug(Call &call) {
    call.master.accounts.update(call.user, [&](User &u) {
        const Json *value = u.data.find(User::KEYS, "debug");
        bool on = call.argument.empty() ? !(value && value->isTrue()) : call.argument == "true"
                || call.argument == "on";
        u.data.set(User::KEYS, "debug", Json(on));
    });
    return {200, call.session.text("debug")};
}

Reply showUser(Call &call) {
    call.required();
    User self = call.account();
    std::optional<User> user = call.master.accounts.user(call.argument);
    if (!self.isAdmin() && (!user || (user->name != self.name && !call.master.accounts.isGroupAdminOf(self, *user)))) {
        return replies::denied();
    }
    if (!user) {
        return {200, "User " + call.argument + " not found"};
    }
    Reply reply = replies::ok().add(call.session.format("user", Session::values(user)));
    int number = 0;
    for (const std::string &note : AccountRules::notes(*user)) {
        reply.add(call.session.text("note", {{"number", std::to_string(++number)}, {"note", note}}));
    }
    if (std::optional<int64_t> end = AccountRules::expires(*user)) {
        reply.add(call.session.text("expireduser", {{"expiredate", formatDate(*end)}}));
    }
    return reply;
}

template<typename T> void sortByName(std::vector<T> &all) {
    std::sort(all.begin(), all.end(), [](const T &a, const T &b) { return compareIgnoreCase(a.name, b.name) < 0; });
}

Reply listUsers(Call &call) {
    std::vector<User> users = call.master.accounts.users();
    Permission permission(call.argument);
    std::erase_if(users, [&](const User &u) {
        return call.argument.empty() ? u.isDeleted() : !permission.allows(&u, call.master.accounts);
    });
    sortByName(users);
    Reply reply(200);
    for (const User &user : users) {
        reply.add(user.name);
    }
    return reply.add("Ok, " + std::to_string(users.size()) + " users listed.");
}

/** How much users give for what they take. */
Reply fairness(Call &call) {
    std::vector<std::string> words = call.words();
    if (words.size() > 1 || (words.size() == 1 && words[0] == "=")) {
        return replies::syntaxError();
    }
    std::vector<User> users;
    if (words.empty()) {
        users = call.master.accounts.users();
    } else if (words[0][0] == '=') {
        std::string group = words[0].substr(1);
        users = members(call, findGroup(call, group, Reply(550, "Requested group " + group + " does not exist")).name);
    } else if (std::optional<User> user = call.master.accounts.user(words[0])) {
        users.push_back(*user);
    } else {
        return {550, "Requested user " + words[0] + " does not exist"};
    }
    if (words.empty() || words[0][0] == '=') {
        std::erase_if(users, [](const User &u) { return u.isDeleted(); });
    }
    sortByName(users);
    Properties config = Properties::loadConfig("fairness.conf");
    auto least = [&](const std::string &level, double fallback) {
        const std::string text = trim(config.get("fairness." + level, ""));
        try {
            size_t end = 0;
            double value = text.empty() ? fallback : std::stod(text, &end);
            if (end == text.size() && !std::isnan(value)) {
                return value;
            }
        } catch (const std::logic_error &) { // not a number, or one that is too big
        }
        logWarn("fairness.conf: fairness." + level + "=" + text + " is not a number, using "
                    + std::to_string(fallback));
        return fallback;
    };
    const double ok = least("ok", 0.5), good = least("good", 1), awesome = least("awesome", 2);
    Reply reply = replies::ok();
    for (const User &user : users) {
        int64_t up = user.uploaded.bytes[TransferCounts::All], down = user.downloaded.bytes[TransferCounts::All];
        Values values{{"username", user.name}, {"bytesup", formatBytes(up)}, {"bytesdn", formatBytes(down)}};
        std::string level = "noratio";
        if (up > 0 && down > 0) {
            double ratio = double(up) / double(down);
            char text[64];
            snprintf(text, sizeof text, "%.2f", ratio);
            values["fairnessratio"] = text;
            level = ratio < ok ? "bad" : ratio < good ? "ok" : ratio < awesome ? "good" : "awesome";
        }
        reply.add(call.session.text("fairness." + level, values));
    }
    return reply;
}

// ---- credits ----

Reply giveCredits(Call &call) {
    std::vector<std::string> words = atLeast(call, 2);
    User user = findUser(call, words[0], false, 200);
    int64_t bytes = parseAmount(words[1]);
    bool enough = true;
    if (!call.account().isAdmin()) {
        call.master.accounts.update(call.user, [&](User &u) {
            enough = u.credits >= bytes;
            u.credits -= enough ? bytes : 0;
        });
    }
    if (!enough) {
        return {452, "You cannot give more credits than you have."};
    }
    call.master.accounts.update(user.name, [&](User &u) { u.credits += bytes; });
    return {200, "OK, gave " + formatBytes(bytes) + " of your credits to " + user.name};
}

Reply takeCredits(Call &call) {
    std::vector<std::string> words = atLeast(call, 2);
    User user = findUser(call, words[0]);
    int64_t bytes = parseAmount(words[1]);
    call.master.accounts.update(user.name, [&](User &u) { u.credits -= bytes; });
    return {200, "OK, removed " + formatBytes(bytes) + " from " + user.name + "."};
}

Reply swapCredits(Call &call) {
    std::vector<std::string> words = atLeast(call, 3);
    User from = findUser(call, words[0], false, 200), to = findUser(call, words[1], false, 200);
    int64_t bytes = parseAmount(words[2]);
    bool enough = false;
    call.master.accounts.update(from.name, [&](User &u) {
        enough = u.credits >= bytes;
        u.credits -= enough ? bytes : 0;
    });
    if (!enough) {
        return {452, "You cannot give more credits than you have."};
    }
    call.master.accounts.update(to.name, [&](User &u) { u.credits += bytes; });
    return {200, "OK, gave " + formatBytes(bytes) + " of " + from.name + "'s credits to " + to.name};
}

Reply showCredits(Call &call) {
    if (call.argument == "*") {
        int64_t total = 0, count = 0;
        for (const User &user : call.master.accounts.users()) {
            total += user.isDeleted() ? 0 : user.credits;
            count += !user.isDeleted();
        }
        return replies::ok().add(call.session.text("credits.total", {{"usercount", std::to_string(count)},
                                                                    {"totalcredits", formatBytes(total)}}));
    }
    std::string name = call.argument.empty() ? call.user : call.argument;
    std::optional<User> user = call.master.accounts.user(name);
    if (!user || user->isDeleted()) {
        return replies::ok().add(call.session.text("credits.error", {{"credituser", name}}));
    }
    return replies::ok().add(call.session.text("credits.user", {{"credituser", user->name},
                                                               {"creditscount", formatBytes(user->credits)}}));
}

// ---- bans ----

void ban(Call &call, const std::string &name, int64_t until, const std::string &reason) {
    call.master.accounts.update(name, [&](User &u) {
        u.setDate("ban_time", until);
        u.setText("banreason", reason);
    });
}

std::string banReason(Call &call, const std::vector<std::string> &words, size_t from, int64_t minutes) {
    return words.size() > from ? "[" + call.user + "] " + joined(words, from)
            : "Banned by " + call.user + " for " + std::to_string(minutes) + "m";
}

int64_t banTime(int64_t minutes) {
    constexpr int64_t MOST = 1000LL * 366 * 24 * 60; // a thousand years
    return nowMillis() + std::clamp<int64_t>(minutes, 0, MOST) * 60000;
}

Reply banUser(Call &call) {
    std::vector<std::string> words = atLeast(call, 2);
    User user = findUser(call, words[0], false, 200);
    int64_t minutes = parseLong(words[1]);
    ban(call, user.name, banTime(minutes), banReason(call, words, 2, minutes));
    return replies::ok();
}

Reply banAll(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    int64_t minutes = parseLong(words[0]);
    for (const User &user : call.master.accounts.users()) {
        if (user.name != call.user && !user.isDeleted()) {
            ban(call, user.name, banTime(minutes), banReason(call, words, 1, minutes));
        }
    }
    return replies::ok();
}

Reply unban(Call &call) {
    call.required();
    ban(call, findUser(call, call.words()[0], false, 200).name, nowMillis(), "");
    return replies::ok();
}

Reply unbanAll(Call &call) {
    for (const User &user : call.master.accounts.users()) {
        if (!user.isDeleted()) {
            ban(call, user.name, nowMillis(), "");
        }
    }
    return replies::ok();
}

Reply bans(Call &call) {
    Reply reply = replies::ok();
    for (const User &user : call.master.accounts.users()) {
        int64_t left = user.number("ban_time") - nowMillis();
        if (left > 0 && !user.isDeleted()) {
            Values values = Session::values(user);
            values["timeleft"] = std::to_string(left / 60000);
            reply.add(call.session.format("bans", values));
        }
    }
    return reply;
}

// ---- connections ----

struct Show {
    bool uploads, downloads, idle, commands, users, speeds;
};

/** Without those that hideinwho hides from the user. */
std::vector<Session::Info> visibleSessions(Call &call) {
    User self = call.account();
    auto permissions = call.master.permissions();
    std::vector<Session::Info> visible;
    for (const auto &session : call.master.sessions()) {
        Session::Info info = session->info();
        if (!permissions->checkPath("hideinwho", &self, call.master.accounts, info.directory)) {
            visible.push_back(std::move(info));
        }
    }
    return visible;
}

/** The connections with the texts "who.up", "who.idle" and so on; only those of one user when it is not empty. */
Reply connections(Call &call, const std::string &type, const Show &show, const std::string &only = "") {
    Reply reply = replies::ok();
    int64_t up = 0, down = 0;
    int uploads = 0, downloads = 0, idle = 0;
    std::vector<Session::Info> all = visibleSessions(call);
    for (const Session::Info &info : all) {
        bool isNew = info.user.empty();
        if (!only.empty() && info.user != only) {
            continue;
        }
        Values values{{"targetuser", isNew ? "<new>" : info.user}, {"ip", info.address},
                {"client", type == "who" || type == "swho" ? info.client : ""},
                {"thread", std::to_string(info.id)}, {"idle", formatDuration(nowMillis() - info.lastActive)},
                {"speed", formatBytes(info.speed) + "/s"}, {"slave", info.slave}, {"file", info.file},
                {"command", info.command}};
        auto add = [&](bool wanted, const char *key) {
            if (wanted) {
                reply.add(call.session.text(type + key, values));
            }
        };
        if (isNew) {
            idle++;
            add(!info.executing && show.idle, ".new");
        } else if (!info.executing) {
            idle++;
            add(show.idle, ".idle");
        } else if (info.direction == Direction::Upload) {
            uploads++;
            up += info.speed;
            add(show.uploads, ".up");
        } else if (info.direction == Direction::Download) {
            downloads++;
            down += info.speed;
            std::optional<Entry> file = call.master.vfs.find(info.file);
            values["percentcomplete"] = std::to_string(!file || file->size <= 0 ? 100
                    : info.transferred * 100 / file->size);
            add(show.downloads, ".down");
        } else {
            add(show.commands, ".command");
        }
    }
    Values values{{"client", ""}, {"currentusers", std::to_string(all.size())},
            {"maxusers", std::to_string(call.master.permissions()->maxUsers)}, {"totalupspeed", formatBytes(up) + "/s"},
            {"totaldnspeed", formatBytes(down) + "/s"}, {"totalspeed", formatBytes(up + down) + "/s"},
            {"xfersup", std::to_string(uploads)}, {"xfersdn", std::to_string(downloads)},
            {"xfers", std::to_string(uploads + downloads)}, {"idlers", std::to_string(idle)}};
    if (!reply.lines.empty() && (show.speeds || show.users)) {
        reply.add("");
    }
    if (show.speeds) {
        reply.add(call.session.text(type + ".statusspeed", values));
    }
    if (show.users) {
        reply.add(call.session.text(type + ".statususers", values));
    }
    return reply;
}

/** Only the lines with the text of the argument, or what to say when there is none. */
Reply filtered(Call &call, const Show &show, const char *empty) {
    Reply reply = connections(call, "who", show);
    std::erase_if(reply.lines, [&](const std::string &line) { return line.find(call.argument) == std::string::npos; });
    return reply.lines.empty() ? reply.add(call.session.text(empty)) : reply;
}

Reply bandwidth(Call &call) {
    int64_t count = 1;
    try {
        count = std::clamp<int64_t>(parseLong(call.argument), 1, 5);
    } catch (const std::invalid_argument &) {
    }
    Reply reply = replies::ok();
    while (true) {
        reply.add(connections(call, "bw", {false, false, false, false, false, true}).lines.front());
        if (--count <= 0 || call.session.stopFlag()) {
            return reply;
        }
        std::this_thread::sleep_for(std::chrono::seconds(1));
    }
}

Reply speed(Call &call) {
    std::string name = call.argument.empty() ? call.user : call.argument;
    std::optional<User> user = call.master.accounts.user(name);
    return !user || user->isDeleted() ? Reply(501, "Invalid username!")
            : connections(call, "speed", {true, true, true, false, false, false}, name);
}

Reply kick(Call &call) {
    call.required();
    size_t space = call.argument.find(' ');
    std::string name = call.argument.substr(0, space);
    std::string message = space == std::string::npos ? "Kicked by " + call.user : call.argument.substr(space + 1);
    for (const auto &session : call.master.sessions()) {
        if (session->user() == name) {
            session->stop(message);
        }
    }
    return replies::ok();
}

Reply kickAll(Call &call) {
    for (const auto &session : call.master.sessions()) {
        if (!session->user().empty() && session->user() != call.user) {
            session->stop(call.argument.empty() ? "Kicked by " + call.user : call.argument);
        }
    }
    return replies::ok();
}

Reply killSession(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    int64_t id;
    try {
        id = parseLong(words[0]);
    } catch (const std::invalid_argument &) {
        throw ImproperUsage();
    }
    for (const auto &session : call.master.sessions()) {
        if (int64_t(session->id) == id) {
            session->stop("Session Killed: " + (words.size() > 1 ? joined(words, 1) : "No Reason Specified"));
        }
    }
    return replies::ok();
}

// ---- groups ----

Reply addGroup(Call &call) {
    call.required();
    checkIsAdmin(call);
    if (call.words().size() != 1) {
        return replies::syntaxError();
    }
    Properties defaults = Properties::loadConfig("defaultgroup.conf");
    float least = parseFloat(defaults.get("min_ratio", "3.0")), most = parseFloat(defaults.get("max_ratio", "3.0"));
    call.master.accounts.createGroup(call.argument);
    call.master.accounts.updateGroup(call.argument, [&](Group &group) {
        group.data.set(Group::KEYS, "created", Json::boxed("date", std::to_string(nowMillis())));
        group.setInt("groupslots", 0);
        group.setInt("leechslots", 0);
        group.data.set(Group::KEYS, "minratio", Json::boxed("float", formatFloat(least)));
        group.data.set(Group::KEYS, "maxratio", Json::boxed("float", formatFloat(most)));
    });
    call.master.accounts.flush();
    return replies::ok().add(call.session.text("addgroup.success", {{"targetgroup", call.argument}}));
}

Reply deleteGroup(Call &call) {
    call.required();
    checkIsAdmin(call);
    if (call.words().size() != 1) {
        return replies::syntaxError();
    }
    Group group = findGroup(call, call.argument, {500, "Group does not exist"});
    if (!members(call, group.name).empty()) {
        return {500, "This group " + group.name + " still has users attached"};
    }
    call.master.accounts.removeGroup(group.name);
    return replies::ok().add(call.session.text("delgroup.success", {{"targetgroup", group.name}}));
}

Reply changeGroup(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    if (words.size() < 2) {
        throw ImproperUsage();
    }
    checkIsAdmin(call);
    std::vector<Group> groups;
    if (words[0] == "*") {
        groups = call.master.accounts.groups();
    } else {
        groups.push_back(findGroup(call, words[0], {550, "Group " + words[0] + " not found"}));
    }
    std::string what = lowerCase(words[1]);
    Values values;
    std::function<void(Group &)> change;
    auto need = [&](size_t least, size_t most) {
        if (words.size() - 2 < least || words.size() - 2 > most) {
            throw Refusal{replies::syntaxError()};
        }
    };
    if (what == "ratio") {
        need(2, 2);
        float least = parseFloat(words[2]), most = parseFloat(words[3]);
        if (least < 1 || most < least) {
            return replies::syntaxError();
        }
        values = {{"minratio", formatFloat(least)}, {"maxratio", formatFloat(most)}};
        change = [=](Group &g) {
            g.data.set(Group::KEYS, "minratio", Json::boxed("float", formatFloat(least)));
            g.data.set(Group::KEYS, "maxratio", Json::boxed("float", formatFloat(most)));
        };
    } else if (what == "slots" || what == "leechslots") {
        need(1, 1);
        std::string key = what == "slots" ? "groupslots" : "leechslots";
        int64_t count = parseLong(words[2]);
        if (count < INT16_MIN || count > INT16_MAX) {
            return replies::syntaxError();
        }
        values = {{key, std::to_string(count)}};
        change = [=](Group &g) { g.setInt(key, count); };
    } else if (what == "created") {
        need(0, 1);
        int64_t date = words.size() > 2 ? parseDate(words[2]) : nowMillis();
        change = [=](Group &g) {
            g.data.set(Group::KEYS, "created", Json::boxed("date", std::to_string(date)));
        };
    } else {
        throw ImproperUsage();
    }
    Reply reply = replies::ok();
    for (const Group &group : groups) {
        call.master.accounts.updateGroup(group.name, change);
        values["targetgroup"] = group.name;
        reply.add(call.session.text("changegroup." + what + ".success", values));
    }
    call.master.accounts.flush();
    return reply;
}

/** Makes a user a member of other groups, or no member when it was one. */
Reply changeMembership(Call &call) {
    call.required();
    std::string argument = call.argument;
    std::replace(argument.begin(), argument.end(), ',', ' ');
    Call withSpaces = {call.master, call.session, call.name, argument, call.user};
    std::vector<std::string> words = atLeast(withSpaces, 2);
    User user = findUser(call, words[0]);
    Reply reply = replies::ok();
    for (size_t i = 1; i < words.size(); i++) {
        std::optional<Group> group = call.master.accounts.group(words[i]);
        if (!group) {
            reply.add("Unknown group " + words[i]);
            continue;
        }
        bool removed = false;
        call.master.accounts.update(user.name, [&](User &u) {
            removed = std::erase(u.groups, group->name) > 0;
            if (!removed) {
                u.groups.push_back(group->name);
            }
        });
        reply.add(user.name + (removed ? " removed from group " : " added to group ") + words[i]);
    }
    call.master.accounts.flush();
    return reply;
}

Reply groupInfo(Call &call) {
    call.required();
    User self = call.account();
    std::optional<Group> group = call.master.accounts.group(call.argument);
    if (!self.isAdmin() && (!group || !group->isAdmin(self.name) || !call.master.accounts.isGroupAdmin(self))) {
        return replies::denied();
    }
    if (!group) {
        throw ImproperUsage();
    }
    Reply reply = replies::ok();
    reply.add(call.session.format("ginfo.head", {{"group", group->name}, {"sp", " "}}));
    std::vector<User> users = members(call, group->name);
    sortByName(users);
    TransferCounts up, down;
    int64_t leechers = 0;
    for (const User &user : users) {
        const char *mark = group->isAdmin(user.name) ? "+" : user.isAdmin() ? "*" : user.isDeleted() ? "!" : " ";
        reply.add(call.session.format("ginfo.user", {{"user", mark + user.name},
                {"fup", std::to_string(user.uploaded.files[0])}, {"mbup", formatBytes(user.uploaded.bytes[0])},
                {"fdn", std::to_string(user.downloaded.files[0])}, {"mbdn", formatBytes(user.downloaded.bytes[0])},
                {"ratio", "1:" + formatFloat(float(user.ratio()))},
                {"wkly", formatBytes(user.number("wkly_allotment"))}}));
        leechers += user.ratio() == 0;
        up.files[0] += user.uploaded.files[0];
        up.bytes[0] += user.uploaded.bytes[0];
        down.files[0] += user.downloaded.files[0];
        down.bytes[0] += user.downloaded.bytes[0];
    }
    int64_t slots = group->number("groupslots"), leechSlots = group->number("leechslots");
    auto text = [](int64_t n) { return std::to_string(n); };
    std::string freeSlots = text(slots - int64_t(users.size())), freeLeechSlots = text(leechSlots - leechers);
    std::string least = formatFloat(float(group->real("minratio"))), most = formatFloat(float(group->real("maxratio")));
    return reply.add(call.session.format("ginfo.tail", {{"allfup", text(up.files[0])}, {"allmbup", formatBytes(up.bytes[0])},
            {"allfdn", text(down.files[0])}, {"allmbdn", formatBytes(down.bytes[0])}, {"slotstotal", text(slots)},
            {"slotsfree", freeSlots}, {"leechtotal", text(leechSlots)}, {"leechfree", freeLeechSlots},
            {"slots", text(slots) + "/" + freeSlots}, {"leechslots", text(leechSlots) + "/" + freeLeechSlots},
            {"minratio", least}, {"maxratio", most}, {"groupratio", least + "/" + most},
            {"created", trim(formatTime(group->number("created"), "%e %b %Y %H:%M:%S"))}}));
}

Reply listGroups(Call &call) {
    std::vector<Group> groups = call.master.accounts.groups();
    sortByName(groups);
    Reply reply(200);
    reply.add("All groups:");
    for (const Group &group : groups) {
        reply.add(group.name);
    }
    return reply;
}

Reply renameGroup(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    if (words.size() != 2) {
        throw ImproperUsage();
    }
    Group group = findGroup(call, words[0], {500, "Group does not exist"});
    Reply reply(200);
    reply.add("Renaming group " + group.name + " to " + words[1]);
    for (const std::string &name : call.master.accounts.renameGroup(group.name, words[1])) {
        reply.add("Changed user " + name);
    }
    return reply;
}

Reply changeGroupAdmin(Call &call) {
    std::vector<std::string> words = atLeast(call, 2);
    Group group = findGroup(call, words[0], {500, "Group " + words[0] + " does not exist"});
    Reply reply = replies::ok();
    for (size_t i = 1; i < words.size(); i++) {
        std::optional<User> user = call.master.accounts.user(words[i]);
        Values values{{"targetgroup", group.name}, {"targetuser", words[i]}};
        if (!user || user->isDeleted()) {
            reply.add(call.session.text("changegroupadmin.bad.user", values));
            continue;
        }
        bool removed = false;
        call.master.accounts.updateGroup(group.name, [&](Group &g) {
            removed = std::erase(g.admins, user->name) > 0;
            if (!removed) {
                g.admins.push_back(user->name);
            }
        });
        reply.add(call.session.text(removed ? "changegroupadmin.remove.user" : "changegroupadmin.add.user", values));
    }
    call.master.accounts.flush();
    return reply;
}

} // namespace

void addUserCommands(Commands &commands) {
    static constexpr Show ALL{true, true, true, true, true, true};
    const std::pair<const char *, Reply (*)(Call &)> forUsers[] = {{"SITE_ADDIP", addIp}, {"SITE_DELIP", deleteIp},
            {"SITE_ADDUSER", [](Call &call) { return createUser(call, false); }},
            {"SITE_GADDUSER", [](Call &call) { return createUser(call, true); }}, {"SITE_CHANGEUSER", changeUsers},
            {"SITE_CHPASS", changePassword}, {"SITE_PASSWD", changeOwnPassword},
            {"SITE_DELUSER", [](Call &call) { return deleteUser(call, false); }},
            {"SITE_DELPURGE", [](Call &call) { return deleteUser(call, true); }}, {"SITE_PURGE", purge},
            {"SITE_READD", readd}, {"SITE_RENUSER", renameUser}, {"SITE_RESET", resetStatistics}, {"SITE_SEEN", seen},
            {"SITE_TAGLINE", tagline}, {"SITE_DEBUG", debug}, {"SITE_USER", showUser}, {"SITE_USERS", listUsers},
            {"SITE_FAIRNESS", fairness},
            {"SITE_GIVE", giveCredits}, {"SITE_TAKE", takeCredits}, {"SITE_SWAP", swapCredits},
            {"Credits", showCredits}, {"SITE_BAN", banUser}, {"SITE_BANALL", banAll}, {"SITE_UNBAN", unban},
            {"SITE_UNBANALL", unbanAll}, {"SITE_BANS", bans},
            {"SITE_WHO", [](Call &call) { return connections(call, "who", ALL); }},
            {"SITE_SWHO", [](Call &call) { return connections(call, "swho", ALL); }},
            {"Leechers", [](Call &call) {
                return filtered(call, {false, true, false, false, false, false}, "download.empty");
            }},
            {"Uploaders", [](Call &call) {
                return filtered(call, {true, false, false, false, false, false}, "upload.empty");
            }},
            {"Idlers", [](Call &call) {
                return filtered(call, {false, false, true, false, false, false}, "idle.empty");
            }},
            {"BW", bandwidth}, {"Speed", speed}, {"SITE_KICK", kick}, {"SITE_KICKALL", kickAll},
            {"SITE_KILL", killSession}};
    for (const auto &[name, command] : forUsers) {
        commands.add(std::string("UserManagementHandler.do") + name, guarded(command));
    }
    const std::pair<const char *, Reply (*)(Call &)> forGroups[] = {{"ADDGROUP", addGroup}, {"DELGROUP", deleteGroup},
            {"CHANGEGROUP", changeGroup}, {"CHGRP", changeMembership}, {"GINFO", groupInfo}, {"GROUPS", listGroups},
            {"GRPREN", renameGroup}, {"CHANGEGROUPADMIN", changeGroupAdmin}};
    for (const auto &[name, command] : forGroups) {
        commands.add(std::string("GroupManagementHandler.doSITE_") + name, guarded(command));
    }
}

} // namespace drftpd
