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
#include "sysop.h"

#include <algorithm>

namespace drftpd {

void Sysop::load(Host &) {
    reload();
    Commands &commands = _master.commands;
    for (const char *command : {"PASS", "USER", "IDNT"}) {
        commands.after(command, 100, [this, command](Call &call, Reply &reply) { afterLogin(call, command, reply); });
    }
    commands.after("CLNT", 100, [this](Call &call, Reply &) { tellClient(call); });
    for (const char *command : {"ADDIP", "ADDUSER", "BAN", "CHANGE", "CHANGEUSER", "CHGRP", "CHPASS", "DELIP", "DELUSER",
            "GADDUSER", "GIVE", "GRPREN", "KICK", "PASSWD", "PURGE", "READD", "RENUSER", "TAGLINE", "TAKE", "UNBAN",
            "CHANGEGROUP", "ADDGROUP", "DELGROUP", "CHANGEGROUPADMIN"}) {
        commands.after(std::string("SITE ") + command, 100, [this](Call &call, Reply &reply) { afterCommand(call, reply); });
    }
}

void Sysop::reload() {
    Properties config = Properties::loadConfig("plugins/sysop.conf");
    std::map<std::string, Shown> shown{{"CLIENT", Shown::Nothing}};
    for (const auto &[key, value] : config.all()) {
        std::string level = trim(value);
        bool isLevel = level.size() == 1 && level[0] >= '0' && level[0] <= '3';
        if (!isLevel) {
            logWarn("sysop.conf: " + key + "=" + level + " must be 0, 1, 2 or 3, using 1 (shows nothing)");
        }
        shown[key] = isLevel ? Shown(level[0] - '0') : Shown::Nothing;
    }
    std::lock_guard lock(_mutex);
    _shown = std::move(shown);
}

bool Sysop::isShown(const std::string &command, bool isSuccess) const {
    std::lock_guard lock(_mutex);
    auto shown = _shown.find(command == "CHANGEUSER" ? "CHANGE" : command);
    return shown == _shown.end() || shown->second == Shown::All
            || shown->second == (isSuccess ? Shown::Successful : Shown::Failed);
}

void Sysop::announce(const std::string &key, const std::string &user, const std::string &message,
                     const Reply &reply) const {
    _master.announce("sysop", "", [key, values = Values{{"user", user}, {"message", message}, {"response", reply.text}}](
            Announcer &to) { to.say(key, values); });
}

void Sysop::afterLogin(Call &call, const std::string &command, const Reply &reply) {
    bool isSuccess = reply.code < 400;
    const std::string &claimed = call.session.claimedUser;
    std::string user = command == "USER" ? call.argument : !call.user.empty() ? call.user
            : !claimed.empty() ? claimed : "unknown";
    if (isShown(command, isSuccess)) {
        announce(isSuccess ? "sysop.login.success" : "sysop.login.failed", user,
                 command == "PASS" || reply.code == 232 ? "LOGIN" : command, reply.code == 0 ? replies::ok() : reply);
    }
    if (isSuccess) {
        tellClient(call);
    }
}

void Sysop::tellClient(Call &call) {
    std::string client = isShown("CLIENT", true) ? call.session.takeClient() : "";
    if (client.empty()) {
        return;
    }
    _master.announce("sysop", "", [values = Values{{"user", call.user}, {"client", client}}](Announcer &to) {
        if (to.hasText("sysop.client")) {
            to.say("sysop.client", values);
        } else { // the theme is from an older version
            to.say(to.fill("${bold}${user}${bold}: client ${client}", values));
        }
    });
}

std::string Sysop::shown(const std::string &command, const std::string &argument) {
    std::vector<std::string> words = split(argument, ' ');
    std::erase(words, "");
    if (command == "PASSWD") {
        return command + " ********";
    }
    size_t names = command == "CHPASS" || command == "ADDUSER" ? 1 : command == "GADDUSER" ? 2 : 0; // then the password
    if (names == 0) {
        return command + " " + argument;
    }
    if (words.size() < names + (command == "GADDUSER" ? 0 : 1)) {
        return "";
    }
    words.resize(names);
    return command + " " + join(words, " ");
}

void Sysop::afterCommand(Call &call, const Reply &reply) {
    std::string command = call.name.substr(call.name.find(' ') + 1), message = shown(command, call.argument);
    bool isSuccess = reply.code < 400;
    if (!message.empty() && isShown(command, isSuccess)) {
        announce(isSuccess ? "sysop.success" : "sysop.failed", call.user, message, reply);
    }
}

} // namespace drftpd
