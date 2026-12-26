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
#include "sitebot.h"

#include "accountrules.h"
#include "announceconfig.h"

#include <algorithm>
#include <filesystem>
#include <sstream>

namespace drftpd {

namespace {

bool exists(const std::string &name) {
    return std::filesystem::exists(configPath(name)) || std::filesystem::exists(configPath(name) + ".dist");
}

/** Text for the channels of one bot. */
class ChannelAnnouncer : public Announcer {
public:
    ChannelAnnouncer(IrcBot &bot, const AnnounceConfig::Route &route) : _bot(bot), _channels(route.channels) {
        section = route.section;
        sectionColor = route.color;
        path = route.path;
    }
    bool hasText(const std::string &key) const override { return _bot.theme()->has(key); }
    std::string format(const std::string &key, const Values &values) const override { return _bot.format(key, values); }
    std::string fill(const std::string &text, Values values) const override {
        values.insert({{"section", section}, {"sectioncolor", sectionColor}, {"path", path}});
        return IrcBot::fill(text, std::move(values));
    }
    void say(const std::string &text) override {
        for (const std::string &channel : _channels) {
            _bot.say(channel, text);
        }
    }

private:
    IrcBot &_bot;
    const std::vector<std::string> _channels;
};

} // namespace

// ---- start and settings ----

bool SiteBot::isActivated() {
    return exists("plugins/irc.conf") && Properties::loadConfig("plugins/irc.conf").isTrue("activated", false);
}

/** The files of a second bot are in config/plugins/irc/<directory>. */
Properties SiteBot::settings(const std::string &directory, const std::string &file) {
    return Properties::loadConfig("plugins/" + (directory.empty() ? "" : "irc/" + directory + "/") + file);
}

std::shared_ptr<const CommandBlocks> SiteBot::commands(const std::string &directory) {
    const std::string own = configPath("commands/irc/" + directory);
    if (std::filesystem::is_directory(own)) {
        return std::make_shared<CommandBlocks>(loadCommandBlocks(own));
    }
    logWarn("There is no " + own + ": the bot takes the commands of config/commands/irc");
    return commands("");
}

std::shared_ptr<const AnnounceConfig> SiteBot::announces(const One &one, const BotConfig &config) const {
    std::vector<std::string> channels;
    for (const IrcChannel &channel : config.channels) {
        channels.push_back(channel.name);
    }
    return std::make_shared<AnnounceConfig>(settings(one.directory, "irc.announce.conf"), channels);
}

void SiteBot::load(Host &host) {
    const Properties main = settings("", "irc.conf");
    std::vector<std::string> directories{""};
    if (main.isTrue("bot.multiple.enable", false)) {
        std::istringstream more(main.get("bot.multiple.directories", ""));
        for (std::string directory; more >> directory;) {
            directories.push_back(directory);
        }
    }
    for (const std::string &directory : directories) {
        One one{directory, nullptr, nullptr};
        BotConfig config(settings(directory, "irc.conf"));
        one.announces = announces(one, config);
        one.bot = std::make_unique<IrcBot>(_master, std::move(config), commands(directory));
        _bots.push_back(std::move(one));
    }

    Commands &all = _master.commands;
    all.add("SiteBotManagement.doSITE_BLOWFISH", [this](Call &call) { return showKeys(call); });
    all.add("SiteBotManagement.doSITE_SETBLOWFISH", [this](Call &call) { return setKey(call); });
    all.add("SiteBotManagement.doSITE_IRC", [this](Call &call) { return control(call); });
    all.add("UserHandler.doIdent", [this](Call &call) { return identify(call); });
    all.add("UserHandler.doUNIdent", [this](Call &call) { return forgetIdent(call); });
    all.add("UserHandler.doInvite", [this](Call &call) { return inviteFromIrc(call); });
    all.add("UserHandler.doSITE_INVITE", [this](Call &call) { return inviteFromSite(call); });

    _master.addAnnouncing([this](const std::string &type, const std::string &path, const Master::Announcement &write) {
        announce(type, path, write);
    });
    host.listen([this](const plugin::Event &event) {
        if (event.type == plugin::Event::Shutdown) {
            _farewell = event.text;
        }
    });
    _master.later([this] { // when the master is ready
        for (const One &one : _bots) {
            one.bot->start();
        }
    });
}

void SiteBot::reload() {
    std::string errors;
    for (One &one : _bots) {
        try {
            BotConfig config(settings(one.directory, "irc.conf"));
            auto routes = announces(one, config);
            one.bot->reload(std::move(config), commands(one.directory));
            std::lock_guard lock(_mutex);
            one.announces = routes;
        } catch (const std::exception &e) { // the others can still be good
            errors += (errors.empty() ? "" : ", ") + std::string(e.what());
        }
    }
    if (!errors.empty()) {
        throw std::runtime_error(errors);
    }
}

void SiteBot::unload() {
    for (const One &one : _bots) {
        one.bot->stop(_farewell);
    }
}

void SiteBot::announce(const std::string &type, const std::string &path, const Master::Announcement &write) {
    std::optional<Entry> found = path.empty() ? std::nullopt : _master.vfs.find(path);
    const bool isDirectory = !found || found->isDirectory(); // it can be gone by now: then it was one
    for (const One &one : _bots) {
        std::shared_ptr<const AnnounceConfig> config;
        {
            std::lock_guard lock(_mutex);
            config = one.announces;
        }
        auto route = path.empty() ? config->route(type)
                                  : config->route(type, path, isDirectory, [this](const std::string &directory) {
                                        return _master.sections()->of(directory);
                                    });
        if (route && !route->channels.empty()) {
            ChannelAnnouncer announcer(*one.bot, *route);
            write(announcer);
        }
    }
}

IrcBot *SiteBot::bot(const std::string &name) const {
    for (const One &one : _bots) {
        if (equalsIgnoreCase(one.bot->name(), name)) {
            return one.bot.get();
        }
    }
    return nullptr;
}

IrcBot *SiteBot::takeBot(std::vector<std::string> &words, Reply &problem) const {
    if (_bots.size() == 1) {
        return _bots[0].bot.get();
    }
    if (words.size() < 2) {
        problem = {500, "Not enough arguments"};
        return nullptr;
    }
    IrcBot *found = bot(words[0]);
    words.erase(words.begin());
    problem = {500, "SiteBot could not be found or failed to load"};
    return found;
}

// ---- Blowfish keys ----

static Reply needsEncryption(const Call &call) {
    const char *key = "blowfish.reject";
    return {530, call.master.theme()->has(key) ? call.session.text(key)
                                               : "This command needs an encrypted connection, " + call.user};
}

Reply SiteBot::showKeys(Call &call) {
    if (!call.session.isEncrypted()) {
        return needsEncryption(call);
    }
    std::vector<std::string> words = call.words();
    if (words.size() > (_bots.size() > 1 ? 1 : 0)) {
        throw ImproperUsage();
    }
    IrcBot *bot = words.empty() ? _bots[0].bot.get() : this->bot(words[0]);
    if (!bot) {
        return {500, "SiteBot could not be found or failed to load"};
    }
    const User user = call.account();
    const auto config = bot->config();
    std::vector<std::string> keys;
    for (const IrcChannel &channel : config->channels) {
        if (!channel.blowfishKey.empty() && channel.permission.allows(&user, _master.accounts)) {
            keys.push_back(channel.name + " - " + nameOf(channel.mode) + " - "
                    + (channel.mode == FishKey::Cbc ? "cbc:" : "") + channel.blowfishKey);
        }
    }
    if (keys.empty()) {
        return {500, "No Blowfish keys found"};
    }
    std::sort(keys.begin(), keys.end());
    Reply reply = replies::ok();
    reply.add(config->botName + ":");
    for (const std::string &key : keys) {
        reply.add(key);
    }
    return reply;
}

Reply SiteBot::setKey(Call &call) {
    call.required();
    if (!call.session.isEncrypted()) {
        return needsEncryption(call);
    }
    std::vector<std::string> words = call.words();
    Reply problem(500);
    IrcBot *bot = takeBot(words, problem);
    if (!bot) {
        return problem;
    }
    std::string key = words[0];
    const bool isCbc = equalsIgnoreCase(key.substr(0, 4), "cbc:");
    key.erase(0, isCbc ? 4 : 0);
    if (key.empty()) {
        return {500, "Blowfish key is empty"};
    }
    if (key.find_first_of("|,") != std::string::npos) { // these separate the keys of the bots
        return {500, "Blowfish key can not have a | or a comma"};
    }
    const auto config = bot->config();
    _master.accounts.update(call.account().name, [&](User &user) {
        IrcLinks::setKey(user, config->botName, key + (isCbc ? "|cbc" : ""));
    });
    bot->forget(call.user);
    Reply reply = replies::ok();
    if (isCbc) {
        return reply.add("Stored a CBC blowfish key for " + config->botName + ", set it as cbc:<key> in FiSH");
    }
    reply.add("Stored an ECB blowfish key for " + config->botName
              + ", FiSH 10 users should set cbc:<key> here and in FiSH to use CBC");
    if (!config->offersEcb) {
        reply.add(config->exchangesKeys ? "This key will be replaced by a DH1080 key exchange unless"
                                          " blowfish.dh1080.ecb=true, use cbc:<key> to keep your own key"
                                        : "This key will not be used unless blowfish.dh1080.ecb=true,"
                                          " use cbc:<key> instead");
    }
    return reply;
}

// ---- SITE IRC ----

Reply SiteBot::control(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    Reply problem(500);
    IrcBot *bot = takeBot(words, problem);
    if (!bot) {
        return problem;
    }
    const std::string command = lowerCase(words[0]);
    words.erase(words.begin());
    const std::string text = join(words, " ");
    if (command == "connect") {
        if (bot->isConnected()) {
            return {500, "The SiteBot is connected already"};
        }
        bot->connect();
    } else if (command == "disconnect" || command == "reconnect") {
        const bool connectsAgain = command == "reconnect";
        bot->disconnect((connectsAgain ? "Reconnect requested by " : "Disconnected by ") + call.user
                        + (text.empty() ? "" : " - " + text), connectsAgain);
    } else if (command == "emptyqueue") {
        logInfo(call.user + " has emptied the queue of " + bot->name());
        bot->emptyQueue();
    } else if (command != "say" && command != "raw") {
        if (text.empty()) {
            return {500, "Not enough arguments"};
        }
        throw ImproperUsage();
    } else if (text.empty()) {
        return {500, "Not enough arguments"};
    } else if (command == "say") {
        for (const std::string &channel : bot->channels()) {
            bot->say(channel, text);
        }
    } else {
        bot->sendRaw(text);
    }
    return replies::ok();
}

// ---- who is who ----

static std::string requester(const Call &call) {
    auto irc = dynamic_cast<const BotSession *>(&call.session);
    return irc ? "irc " + limitKey(irc->mask.substr(irc->mask.rfind('@') + 1)) : "ftp " + call.user;
}

std::optional<User> SiteBot::login(const std::string &name, const std::string &password, const Call &call) {
    const std::string who = requester(call);
    if (!_throttle.reserve(who)) {
        logInfo("Not checking the password for " + name + " from " + who + ": too many failures");
        return std::nullopt;
    }
    std::optional<User> user = _master.accounts.user(name);
    if (!user) {
        logWarn("There is no user " + name + ", the name comes from " + who);
        return std::nullopt;
    }
    if (!_master.accounts.checkPassword(name, password)) {
        logWarn("Wrong password for " + name + " from " + who);
        if (_throttle.failedFor(name, who)) {
            logWarn("Many different IRC or FTP users have tried a wrong password for " + name);
        }
        return std::nullopt;
    }
    _throttle.succeeded(who);
    if (user->isDeleted() || AccountRules::isExpired(*user)) {
        logInfo("The user " + name + " is deleted or expired: nothing for " + who);
        return std::nullopt;
    }
    return user;
}

std::optional<Reply> SiteBot::identify(Call &call) {
    std::vector<std::string> words = call.words();
    if (words.size() < 2) {
        throw ImproperUsage();
    }
    auto session = dynamic_cast<BotSession *>(&call.session);
    if (!session) {
        return Reply(500, "This command is for IRC");
    }
    if (std::optional<User> user = login(words[0], words[1], call)) {
        const std::string name = session->bot.name();
        _master.accounts.update(user->name, [&](User &u) { IrcLinks::setMask(u, name, session->mask); });
        session->bot.lookAgain(session->nick);
        const std::string text = "Set IRC ident to '" + session->mask + "' for " + user->name + " on bot " + name;
        logInfo(text);
        session->say(text);
    }
    return std::nullopt;
}

std::optional<Reply> SiteBot::forgetIdent(Call &call) {
    call.required();
    const std::vector<std::string> words = call.words();
    auto session = dynamic_cast<BotSession *>(&call.session);
    std::optional<User> account = call.user.empty() ? std::nullopt : _master.accounts.user(call.user);
    std::optional<User> user;
    if (!session && account && (account->name == words[0]
            || Permission(call.setting("unident.others", "=siteop")).allows(&*account, _master.accounts))) {
        user = _master.accounts.user(words[0]);
        if (!user) {
            return Reply(550, "No such user " + words[0]);
        }
    } else if (words.size() < 2) {
        throw ImproperUsage();
    } else if (!(user = login(words[0], words[1], call))) {
        return session ? std::nullopt : std::optional(replies::denied());
    }
    _master.accounts.update(user->name, [](User &u) { IrcLinks::clearMasks(u); });
    for (const One &one : _bots) {
        one.bot->forget(user->name);
    }
    logInfo("Unset IRC ident for " + user->name);
    if (!session) {
        return Reply(200, "IRC ident cleared for " + user->name);
    }
    session->say("Unset IRC ident for " + user->name);
    return std::nullopt;
}

/** The message about it, and the invites to the channels that the user may be in. */
void SiteBot::tellInvite(IrcBot &bot, const std::string &nick, const User &user, bool isAllowed) {
    for (const One &one : _bots) {
        if (one.bot.get() != &bot) {
            continue;
        }
        std::lock_guard lock(_mutex);
        if (auto route = one.announces->route("invite")) {
            ChannelAnnouncer(bot, *route).Announcer::say(isAllowed ? "invite.success" : "invite.failed",
                    {{"user", user.name}, {"group", user.group}, {"nick", nick}});
        }
    }
    if (isAllowed) {
        for (const IrcChannel &channel : bot.config()->channels) {
            if (channel.permission.allows(&user, _master.accounts)) {
                bot.invite(nick, channel.name);
            }
        }
    }
}

std::optional<Reply> SiteBot::inviteFromIrc(Call &call) {
    std::vector<std::string> words = call.words();
    if (words.size() < 2) {
        throw ImproperUsage();
    }
    auto session = dynamic_cast<BotSession *>(&call.session);
    if (!session) {
        return Reply(500, "This command is for IRC");
    }
    if (std::optional<User> user = login(words[0], words[1], call)) {
        const std::string name = session->bot.name();
        _master.accounts.update(user->name, [&](User &u) { IrcLinks::setMask(u, name, session->mask); });
        session->bot.lookAgain(session->nick);
        logInfo("Invited " + session->mask + " as user " + user->name);
        tellInvite(session->bot, session->nick, *user, true);
    } else if ((user = _master.accounts.user(words[0]))) {
        tellInvite(session->bot, session->nick, *user, false);
    }
    return std::nullopt;
}

Reply SiteBot::inviteFromSite(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    IrcBot *bot = _bots[0].bot.get();
    if (words.size() > 1) {
        bot = this->bot(words[0]);
        words.erase(words.begin());
    }
    if (!bot) {
        return {500, "SiteBot could not be found or failed to load"};
    }
    const std::string &nick = words[0];
    const User user = call.account();
    logInfo("Inviting " + user.name + " with nickname " + nick + " using bot " + bot->name());
    bot->link(nick, user.name);
    tellInvite(*bot, nick, user, true);
    return {200, "Inviting " + nick + (_bots.size() > 1 ? " with bot " + bot->name() : "")};
}

} // namespace drftpd
