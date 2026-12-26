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
#include "bot.h"

#include "accountrules.h"
#include "master.h"

#include <algorithm>
#include <fcntl.h>
#include <unistd.h>

namespace drftpd {

namespace {

using std::chrono::milliseconds;
using std::chrono::minutes;
using std::chrono::seconds;

constexpr minutes SILENCE(5), LONGEST_SASL_PAUSE(60), LOOK_AGAIN(1), FORGET_PERSON(360), WAIT_FOR_NICK(5);
constexpr size_t MOST_LINES = 10000, MOST_WAITING = 1000, LONGEST_PING = 80, LEAST_LINE = 8;
const std::string KEY_OWNER = "org.drftpd.master.sitebot.UserDetails", KEY_NAME = "blowfishkey";

std::string maskOf(const IrcLine &line) {
    return line.nick + "!" + line.login + "@" + line.host;
}

bool isChannel(const std::string &target) {
    return !target.empty() && std::string("#&+!").find(target[0]) != std::string::npos;
}

FishKey fishKey(const std::string &stored, bool takesEcb) {
    std::vector<std::string> parts = split(stored, '|');
    return FishKey(parts[0], parts.size() > 1 ? modeNamed(parts[1]).value_or(FishKey::Ecb) : FishKey::Ecb, takesEcb);
}

std::string storedKeyOf(const std::string &key, FishKey::Mode mode) {
    return key + "|" + nameOf(mode);
}

} // namespace

// ---- user files ----

std::string IrcLinks::maskOf(const User &user, const std::string &bot) {
    return valueOf(user.text("ircident"), bot);
}

void IrcLinks::setMask(User &user, const std::string &bot, const std::string &mask) {
    user.setText("ircident", withValue(user.text("ircident"), bot, mask));
}

void IrcLinks::clearMasks(User &user) {
    user.setText("ircident", "");
}

bool IrcLinks::hasKeys(const User &user) {
    return user.data.find(KEY_OWNER, KEY_NAME) != nullptr;
}

std::string IrcLinks::keyOf(const User &user, const std::string &bot) {
    const Json *keys = user.data.find(KEY_OWNER, KEY_NAME);
    return keys ? valueOf(keys->text(), bot) : "";
}

void IrcLinks::setKey(User &user, const std::string &bot, const std::string &key) {
    const Json *keys = user.data.find(KEY_OWNER, KEY_NAME);
    user.data.set(KEY_OWNER, KEY_NAME, Json(withValue(keys ? keys->text() : "", bot, key)));
}

// ---- start and end ----

IrcBot::IrcBot(Master &master, BotConfig config, std::shared_ptr<const CommandBlocks> commands)
    : _master(master), _config(std::make_shared<BotConfig>(std::move(config))), _commands(std::move(commands)),
      _theme(std::make_shared<Theme>(configPath("themes/irc"))) {
    int fds[2];
    if (pipe(fds) != 0) {
        throw NetError("Cannot make a pipe: " + errnoText(errno));
    }
    for (int i = 0; i < 2; i++) {
        _wake[i].reset(fds[i]);
        fcntl(fds[i], F_SETFD, FD_CLOEXEC);
        fcntl(fds[i], F_SETFL, O_NONBLOCK);
    }
}

IrcBot::~IrcBot() {
    stop("");
}

void IrcBot::start() {
    if (_breaks) { // stopped before
        return;
    }
    for (const std::string &warning : config()->warnings()) {
        logWarn(warning);
    }
    _thread = std::thread([this] { run(); });
}

void IrcBot::stop(const std::string &reason) {
    {
        Lock lock(_mutex);
        _isStopping = true;
        _quitMessage = reason;
        _breaks = true;
        _waiting.clear();
        for (BotSession *session : _sessions) {
            session->isStopped = true;
        }
    }
    _changed.notify_all();
    _hasWork.notify_all();
    wake();
    if (_thread.joinable()) {
        _thread.join();
    }
    for (std::thread &worker : _workers) {
        worker.join();
    }
    _workers.clear();
}

void IrcBot::reload(BotConfig config, std::shared_ptr<const CommandBlocks> commands) {
    for (const std::string &warning : config.warnings()) {
        logWarn(warning);
    }
    auto theme = std::make_shared<Theme>(configPath("themes/irc"));
    Lock lock(_mutex);
    _config = std::make_shared<BotConfig>(std::move(config));
    _commands = std::move(commands);
    _theme = std::move(theme);
    if (!_isLoggedIn || _joinsAt) {
        return;
    }
    for (const auto &[channel, members] : _members) {
        if (!_config->channel(channel)) {
            sendNow("PART " + channel + " :No longer servicing this channel");
        }
    }
    joinChannels();
}

IrcBot::Config IrcBot::config() const {
    Lock lock(_mutex);
    return _config;
}

std::shared_ptr<const Theme> IrcBot::theme() const {
    Lock lock(_mutex);
    return _theme;
}

std::string IrcBot::fill(const std::string &text, Values values) {
    values.insert({{"bold", "\x02"}, {"coloroff", "\x0f"}, {"color", "\x03"}, {"underline", "\x1f"}});
    return fillTemplate(text, values);
}

std::string IrcBot::format(const std::string &key, Values values) const {
    return fill(theme()->text(key), std::move(values));
}

// ---- the connection ----

void IrcBot::wake() {
    (void) !write(_wake[1].get(), "x", 1);
}

void IrcBot::waitFor(Clock::duration time) {
    std::unique_lock lock(_mutex);
    _changed.wait_for(lock, time, [&] { return _isStopping || _connectsNow; });
}

void IrcBot::run() {
    for (;;) {
        {
            std::unique_lock lock(_mutex);
            _changed.wait(lock, [&] { return _isStopping || _isWanted; });
            if (_isStopping) {
                return;
            }
            _connectsNow = false;
            _breaks = false;
        }
        Clock::duration pause = seconds(30);
        try {
            pause = connectOnce();
        } catch (const std::exception &e) { // must not end the bot
            logError(std::string("The sitebot failed: ") + e.what());
        }
        waitFor(pause);
    }
}

/** One connection from its start to its end; the time to wait before the next one. */
Clock::duration IrcBot::connectOnce() {
    const Config config = this->config(); // for all of the connection: a new nick or server counts from the next one on
    const IrcServer &server = config->servers[_nextServer++ % config->servers.size()];
    const Clock::duration pause = milliseconds(config->connectDelay);
    bool usesSasl = server.usesSasl() && !_withoutCertificate.erase(server.number);
    if (const std::string problem = server.saslProblem(); usesSasl && !problem.empty()) {
        logError("SASL can not be used with " + server.name() + ": " + problem);
        usesSasl = false;
    }
    try {
        if (!usesSasl && server.hasSaslRequired && server.usesSasl()) {
            throw SaslError(server.key() + ".sasl.required=true: no connection without SASL");
        }
        IrcConnection connection(*config, server, *_master.config(), usesSasl, _breaks);
        std::vector<IrcLine> lines = connection.login();
        logInfo(config->botName + " is connected to " + server.name() + " as " + connection.nick);
        if (usesSasl) {
            _saslFailures = 0;
        }
        {
            Lock lock(_mutex);
            _nick = connection.nick;
            _mask = connection.mask;
            _members.clear();
            _urgent.clear();
            for (const IrcLine &line : lines) {
                handle(line);
            }
            loggedIn();
        }
        _isLoggedIn = true;
        serve(connection);
    } catch (const SaslError &e) {
        if (dynamic_cast<const ClientCertificateError *>(&e) && !server.hasSaslRequired) {
            logWarn("SASL EXTERNAL failed on " + server.name() + " (" + e.what()
                    + "). The next attempt is without SASL and the certificate");
            _withoutCertificate.insert(server.number);
        } else if (!_breaks) {
            Clock::duration longer = std::max<Clock::duration>(pause, seconds(1));
            for (int i = 0; i < _saslFailures && longer < LONGEST_SASL_PAUSE; i++) {
                longer = std::min<Clock::duration>(longer * 2, std::max<Clock::duration>(pause, LONGEST_SASL_PAUSE));
            }
            _saslFailures++;
            logWarn("No connection to " + server.name() + ": " + e.what() + ". The next attempt is in "
                    + std::to_string(std::chrono::duration_cast<seconds>(longer).count()) + " seconds");
            return longer;
        }
    } catch (const NetError &e) {
        if (!_breaks) {
            logWarn((_isLoggedIn ? "The connection to " : "No connection to ") + server.name() + ": " + e.what());
        }
    }
    _isLoggedIn = false;
    Lock lock(_mutex);
    _members.clear();
    _joinsAt.reset();
    return pause;
}

/** The part after the login. Returns when the bot shall quit. */
void IrcBot::serve(IrcConnection &connection) {
    auto lastInput = Clock::now(), nextMessage = lastInput;
    bool hasAsked = false;
    try {
        for (;;) {
            sendUrgent(connection);
            const auto now = Clock::now();
            std::string message;
            auto next = now + seconds(60);
            {
                Lock lock(_mutex);
                if (_joinsAt && *_joinsAt <= now) {
                    joinChannels();
                    continue;
                }
                if (_joinsAt) {
                    next = std::min(next, *_joinsAt);
                } else if (!_queue.empty() && nextMessage <= now) {
                    message = std::move(_queue.front());
                    _queue.pop_front();
                    nextMessage = now + milliseconds(_config->sendDelay);
                }
                if (!_joinsAt && !_queue.empty()) {
                    next = std::min(next, nextMessage);
                }
            }
            if (!message.empty()) {
                connection.send(message);
            }
            int wait = int(std::max<int64_t>(0, std::chrono::ceil<milliseconds>(next - Clock::now()).count()));
            while (std::optional<IrcLine> line = connection.read(wait, _wake[0].get())) {
                lastInput = Clock::now();
                hasAsked = false;
                wait = 0;
                Lock lock(_mutex);
                handle(*line);
                if (!_urgent.empty()) {
                    break; // answers first
                }
            }
            char buffer[64];
            while (::read(_wake[0].get(), buffer, sizeof buffer) > 0) {}
            if (Clock::now() - lastInput > SILENCE * 2) {
                throw NetError("The server does not answer any more");
            }
            if (!hasAsked && Clock::now() - lastInput > SILENCE) {
                hasAsked = true;
                connection.send("PING :" + std::to_string(nowMillis()));
            }
        }
    } catch (const NetError &) {
        if (!_breaks) {
            throw;
        }
    }
    std::string reason;
    {
        Lock lock(_mutex);
        reason = _quitMessage;
        _breaks = false;
    }
    connection.quit(reason);
}

void IrcBot::sendUrgent(IrcConnection &connection) {
    std::deque<std::string> lines;
    {
        Lock lock(_mutex);
        lines.swap(_urgent);
    }
    for (const std::string &line : lines) {
        connection.send(line);
    }
}

void IrcBot::loggedIn() {
    for (const std::string &command : _config->connectCommands) {
        sendNow(command);
    }
    if (const auto &nickserv = _config->nickserv; nickserv.isOn) {
        if (nickserv.registers) {
            sendNow(nickserv.joinsGroup ? "PRIVMSG nickserv :group " + nickserv.nick + " " + nickserv.password
                                        : "PRIVMSG nickserv :register " + nickserv.password + " " + nickserv.email);
        }
        sendNow("PRIVMSG nickserv :identify " + nickserv.password);
    }
    if (!_config->modes.empty()) {
        sendNow("MODE " + _nick + " " + _config->modes);
    }
    _joinsAt = Clock::now() + milliseconds(_config->nickserv.delay);
}

/** Those that it is not in yet. */
void IrcBot::joinChannels() {
    if (_joinsAt) {
        for (const std::string &channel : _config->chanservInvites) {
            sendNow("PRIVMSG chanserv :invite " + channel);
        }
        _joinsAt.reset();
    }
    for (const IrcChannel &channel : _config->channels) {
        if (_config->usesBlowfish && channel.blowfishKey.empty()) {
            logError("The channel " + channel.name + " has no Blowfish key: the bot does not join it");
        } else if (!_members.count(channel.name)) {
            sendNow("JOIN " + channel.name + (channel.key.empty() ? "" : " " + channel.key));
        }
    }
}

// ---- SITE IRC ----

void IrcBot::connect() {
    {
        Lock lock(_mutex);
        _isWanted = _connectsNow = true;
    }
    _changed.notify_all();
}

void IrcBot::disconnect(const std::string &message, bool connectsAgain) {
    {
        Lock lock(_mutex);
        _isWanted = connectsAgain;
        _connectsNow = false;
        _quitMessage = message;
        _breaks = true;
    }
    wake();
}

void IrcBot::emptyQueue() {
    Lock lock(_mutex);
    _queue.clear();
}

void IrcBot::sendRaw(const std::string &line) {
    Lock lock(_mutex);
    sendNow(line);
}

std::vector<std::string> IrcBot::channels() const {
    Lock lock(_mutex);
    std::vector<std::string> names;
    for (const IrcChannel &channel : _config->channels) {
        if (!_config->usesBlowfish || !channel.blowfishKey.empty()) {
            names.push_back(channel.name);
        }
    }
    return names;
}

void IrcBot::invite(const std::string &nick, const std::string &channel) {
    Lock lock(_mutex);
    queue("INVITE " + nick + " " + channel);
}

// ---- output ----

void IrcBot::sendNow(const std::string &line) {
    if (_urgent.size() < MOST_LINES) {
        _urgent.push_back(line);
        wake();
    }
}

void IrcBot::queue(const std::string &line) {
    if (_queue.size() >= MOST_LINES) {
        logWarn("Too many lines wait for IRC: one is lost");
        return;
    }
    _queue.push_back(line);
    if (_queue.size() == 1) {
        wake();
    }
}

std::shared_ptr<const FishKey> IrcBot::keyOfChannel(const IrcChannel &channel) const {
    return channel.blowfishKey.empty() ? nullptr
                                       : std::make_shared<FishKey>(channel.blowfishKey, channel.mode, _config->takesEcb);
}

void IrcBot::say(const std::string &target, const std::string &text) {
    Lock lock(_mutex);
    sayLocked(target, text);
}

void IrcBot::sayLocked(const std::string &target, const std::string &text) {
    std::shared_ptr<const FishKey> key;
    if (_config->usesBlowfish) {
        if (isChannel(target)) {
            const IrcChannel *channel = _config->channel(target);
            key = channel ? keyOfChannel(*channel) : nullptr;
        } else if (auto person = _people.find(target); person != _people.end()) {
            key = person->second.key;
        }
        if (!key) {
            return;
        }
    }
    // the server puts ":<mask> " in front of it and cuts what is too long then
    const size_t others = _mask.size() + target.size() + 14;
    size_t room = _config->longestLine > others ? _config->longestLine - others : 0;
    room = std::max(key ? key->room(room) : room, LEAST_LINE);
    for (const std::string &part : split(text, '\n')) {
        for (const std::string &line : splitText(oneLine(part, part.size()), room)) {
            if (!line.empty()) {
                queue("PRIVMSG " + target + " :" + (key ? key->encrypt(line) : line));
            }
        }
    }
}

// ---- input ----

void IrcBot::handle(const IrcLine &line) {
    const std::string &command = line.command;
    const bool isOwn = equalsIgnoreCase(line.nick, _nick);
    if (command == "PING") {
        sendNow("PONG :" + line.last());
    } else if (line.is("PRIVMSG", 2)) {
        handleMessage(line);
    } else if (line.is("NOTICE", 2)) {
        handleKeyExchange(line);
    } else if (line.is("JOIN", 1)) {
        if (isOwn || _members.count(line.param(0))) {
            _members[line.param(0)].insert(line.nick);
        }
    } else if (line.is("PART", 1) || line.is("KICK", 2)) {
        const std::string &nick = command == "KICK" ? line.param(1) : line.nick;
        if (command == "KICK") {
            _pending.erase(nick);
        }
        if (equalsIgnoreCase(nick, _nick)) {
            _members.erase(line.param(0));
        } else if (auto channel = _members.find(line.param(0)); channel != _members.end()) {
            channel->second.erase(nick);
        }
        if (!isInChannel(nick)) {
            _people.erase(nick);
        }
    } else if (line.is("NICK", 1)) {
        const std::string &nick = line.param(0);
        for (auto &[channel, members] : _members) {
            if (members.erase(line.nick)) {
                members.insert(nick);
            }
        }
        if (isOwn) {
            _nick = nick;
        }
        _pending.erase(line.nick);
        if (auto entry = _people.extract(line.nick); entry && entry.mapped().mask == maskOf(line)) {
            Person person = std::move(entry.mapped());
            person.nick = nick;
            person.mask = nick + "!" + line.login + "@" + line.host;
            _people.insert_or_assign(nick, std::move(person));
        }
    } else if (command == "QUIT") {
        gone(line.nick);
    } else if (line.is("INVITE", 2)) {
        handleInvite(line);
    } else if (command.size() == 3 && command.find_first_not_of("0123456789") == std::string::npos) {
        handleNumber(line);
    }
}

void IrcBot::handleNumber(const IrcLine &line) {
    if (line.is("353", 4)) { // the nicks of a channel, with @ or + and the like
        for (std::string nick : split(line.last(), ' ')) {
            nick.erase(0, std::min(nick.find_first_not_of("~&@%+!*."), nick.size()));
            if (!nick.empty()) {
                _members[line.param(2)].insert(nick);
            }
        }
    } else if (line.is("396", 2)) {
        _mask = withHost(_mask, line.param(1));
    } else if (line.is("311", 4)) { // the answer to the WHOIS of link()
        const std::string &nick = line.param(1);
        if (auto entry = _pending.extract(nick); entry && Clock::now() < entry.mapped().end) {
            const std::string mask = nick + "!" + line.param(2) + "@" + line.param(3), user = entry.mapped().user;
            _master.accounts.update(user, [&](User &u) { IrcLinks::setMask(u, _config->botName, mask); });
            _people.erase(nick);
            logInfo("The IRC user " + mask + " is now " + user + " for " + _config->botName);
        }
    }
}

bool IrcBot::isInChannel(const std::string &nick) const {
    return std::any_of(_members.begin(), _members.end(), [&](const auto &c) { return c.second.count(nick) > 0; });
}

void IrcBot::gone(const std::string &nick) {
    for (auto &[channel, members] : _members) {
        members.erase(nick);
    }
    _pending.erase(nick);
    _people.erase(nick);
}

bool IrcBot::isAllowed(RateLimiter &limiter, const std::string &what, const std::string &who, const std::string &nick) {
    if (limiter.accept(who)) {
        return true;
    }
    if (int refused = limiter.refusedToReport()) {
        logWarn("Too many " + what + ": " + std::to_string(refused) + " ignored since the last such line, the latest from "
                + nick + " (" + who + ")");
    }
    return false;
}

/** The text of an encrypted line; nothing when there is no key for it or it is the wrong one. */
std::optional<FishKey::Text> IrcBot::decrypt(const IrcLine &line, const std::string &channel) {
    std::shared_ptr<const FishKey> key;
    if (channel.empty()) {
        Person &sender = person(line.nick, maskOf(line));
        userOf(sender);
        key = sender.key;
    } else if (const IrcChannel *known = _config->channel(channel)) {
        key = keyOfChannel(*known);
    }
    std::optional<FishKey::Text> text = key ? key->decrypt(line.last()) : std::nullopt;
    if (text) {
        std::erase_if(text->text, [](char c) { return c == '\r' || c == '\n' || c == '\0'; });
    }
    return text;
}

void IrcBot::handleMessage(const IrcLine &line) {
    const std::string channel = isChannel(line.param(0)) ? line.param(0) : "";
    std::string text = line.last();
    if (text.size() > 1 && text.front() == '\x01' && text.back() == '\x01') {
        handleCtcp(line, text.substr(1, text.size() - 2));
        return;
    }
    bool isCut = false;
    if (_config->usesBlowfish) {
        if (!FishKey::isEncrypted(text)) {
            const std::string mask = maskOf(line);
            if (channel.empty() && _people.count(line.nick)) {
                Person *sender = known(line.nick, mask);
                bool isLinked = sender && !sender->user.empty() && !userOf(*sender).empty();
                if (isAllowed(isLinked ? _linkedHintLimit : _hintLimit, "private messages without encryption",
                              limitKey(line.host), line.nick)) {
                    queue("PRIVMSG " + line.nick + " :Use site command "
                          + (_config->exchangesKeys ? "or DH1080 key-exchange " : "")
                          + "to set a BlowfishManager key before sending a private message");
                }
            }
            punish(line);
            return;
        }
        std::optional<FishKey::Text> decrypted = decrypt(line, channel);
        if (!decrypted) {
            return;
        }
        text = decrypted->text;
        isCut = decrypted->isCut;
    }
    if (text.starts_with(_config->trigger) && !isCut) { // the end of a cut command is not known
        handleCommand(line, channel, text.substr(_config->trigger.size()));
    }
    plugin::Event event{plugin::Event::IrcMessage};
    event.text = text;
    event.nick = line.nick;
    event.channel = channel;
    event.bot = _config->botName;
    _master.publish(event);
}

void IrcBot::punish(const IrcLine &line) {
    if (_config->punishment == BotConfig::Ignore) {
        return;
    }
    for (const auto &[channel, members] : _members) {
        if (members.count(line.nick)) {
            if (_config->punishment == BotConfig::Ban) {
                sendNow("MODE " + channel + " +b " + maskOf(line));
            }
            sendNow("KICK " + channel + " " + line.nick + " :" + _config->punishReason);
        }
    }
}

void IrcBot::handleCtcp(const IrcLine &line, const std::string &request) {
    std::string answer;
    if (request == "VERSION") {
        answer = "VERSION " + (_config->version.empty() ? "DrFTPD SiteBot " + displayVersion() : _config->version);
    } else if (request.starts_with("PING ")) {
        answer = "PING " + splitText(request.substr(5), LONGEST_PING)[0];
    } else if (request == "TIME") {
        answer = "TIME " + formatDate(nowMillis());
    } else if (request == "FINGER") {
        answer = "FINGER " + (_config->finger.empty() ? "You ought to be arrested for fingering a bot!" : _config->finger);
    }
    if (!answer.empty() && _config->answersCtcp
        && isAllowed(_ctcpLimit, "CTCP requests", limitKey(line.host), line.nick)) {
        sendNow("NOTICE " + line.nick + " :\x01" + answer + "\x01");
    }
}

void IrcBot::handleInvite(const IrcLine &line) {
    const IrcChannel *channel = _config->channel(line.param(1));
    if (_config->joinsWhenInvited && channel && isAllowed(_inviteLimit, "invites", channel->name, line.nick)
        && (!_config->usesBlowfish || !channel->blowfishKey.empty())) {
        sendNow("JOIN " + channel->name + (channel->key.empty() ? "" : " " + channel->key));
    }
}

// ---- keys ----

void IrcBot::handleKeyExchange(const IrcLine &line) {
    if (!equalsIgnoreCase(line.param(0), _nick) || !line.last().starts_with("DH1080") || !_config->usesBlowfish
        || !_config->exchangesKeys) {
        return;
    }
    const std::string &nick = line.nick, mask = maskOf(line);
    std::optional<Dh1080::Message> message = Dh1080::parse(line.last());
    if (!message) {
        logWarn("A DH1080 message from " + nick + " can not be read");
        return;
    }
    // without a word for the mode it is ECB
    std::optional<FishKey::Mode> mode = message->mode.empty() ? FishKey::Ecb : modeNamed(message->mode);
    if (mode && !(*mode == FishKey::Cbc ? _config->offersCbc : _config->offersEcb)) {
        mode.reset();
    }
    std::shared_ptr<Dh1080> exchange;
    if (!mode) {
        logWarn("No key exchange with " + nick + ": the mode " + (message->mode.empty() ? "ECB" : message->mode)
                + " is not known or not on (blowfish.dh1080.cbc, blowfish.dh1080.ecb)");
        if (!message->isInit) {
            _exchanges.refuse(nick);
        }
        return;
    }
    if (message->isInit) {
        if (!Dh1080::isValid(message->publicKey)) {
            logWarn("The DH1080 key of " + nick + " is not valid");
            return;
        }
        const std::string who = limitKey(line.host);
        Person *sender = known(nick, mask);
        bool isLinked = sender && !userOf(*sender).empty();
        if (!isLinked && !_exchangeLimit.refuses(who)) {
            isLinked = !userOf(person(nick, mask)).empty();
        }
        if (!isAllowed(isLinked ? _linkedExchangeLimit : _exchangeLimit, "DH1080 messages", who, nick)) {
            return;
        }
        exchange = std::make_shared<Dh1080>();
        _exchanges.cancel(nick);
        queue("NOTICE " + nick + " :DH1080_FINISH " + exchange->publicKey() + (*mode == FishKey::Cbc ? " CBC" : ""));
    } else if (!(exchange = _exchanges.finish(nick))) {
        logWarn("There is no key exchange with " + nick + ", or it took too long");
        return;
    }
    if (std::optional<std::string> key = exchange->sharedKey(message->publicKey)) {
        setKey(person(nick, mask), storedKeyOf(*key, *mode));
    } else {
        logWarn("The DH1080 key of " + nick + " is not valid");
    }
}

void IrcBot::startKeyExchange(const std::string &nick) {
    if (!_config->usesBlowfish || !_config->exchangesKeys || !(_config->offersCbc || _config->offersEcb)) {
        return;
    }
    if (auto exchange = _exchanges.start(nick)) {
        queue("NOTICE " + nick + " :DH1080_INIT " + exchange->publicKey() + (_config->offersCbc ? " CBC" : ""));
    }
}

/** For the person, and for the user when there is one. */
void IrcBot::setKey(Person &person, const std::string &storedKey) {
    person.key = std::make_shared<FishKey>(fishKey(storedKey, _config->takesEcb));
    person.storedKey = storedKey;
    if (!person.user.empty()) {
        _master.accounts.update(person.user, [&](User &user) {
            if (IrcLinks::keyOf(user, _config->botName) != storedKey) {
                IrcLinks::setKey(user, _config->botName, storedKey);
            }
        });
    }
}

// ---- users ----

IrcBot::Person *IrcBot::known(const std::string &nick, const std::string &mask) {
    auto person = _people.find(nick);
    return person != _people.end() && person->second.mask == mask ? &person->second : nullptr;
}

IrcBot::Person &IrcBot::person(const std::string &nick, const std::string &mask) {
    const auto now = Clock::now();
    std::erase_if(_people, [&](const auto &entry) {
        const Person &p = entry.second;
        return (now - p.lastSeen > FORGET_PERSON && !p.commands)
                || (compareIgnoreCase(entry.first, nick) == 0 && p.mask != mask);
    });
    auto [entry, isNew] = _people.try_emplace(nick);
    Person &person = entry->second;
    person.lastSeen = now;
    if (isNew) {
        person.nick = nick;
        person.mask = mask;
        lookUp(person);
    }
    return person;
}

/** Whose nick it is, and the key of that user. */
void IrcBot::lookUp(Person &person) {
    person.nextLookup = Clock::now() + LOOK_AGAIN;
    const std::string &bot = _config->botName;
    std::optional<User> user = _master.accounts.find([&](const User &u) {
        return IrcLinks::maskOf(u, bot) == person.mask;
    });
    if (!user) {
        return;
    }
    person.user = user->name;
    person.linkedMask = person.mask;
    if (!person.storedKey.empty()) {
        setKey(person, person.storedKey);
    } else if (const std::string stored = IrcLinks::keyOf(*user, bot); !stored.empty() && stored[0] != '|') {
        std::vector<std::string> parts = split(stored, '|');
        std::optional<FishKey::Mode> mode = parts.size() > 1 ? modeNamed(parts[1]) : FishKey::Ecb;
        if (mode && (*mode == FishKey::Cbc ? _config->offersCbc : _config->offersEcb)) {
            setKey(person, stored);
        } else {
            logInfo("The Blowfish key of " + user->name + " has a mode that is not on: asking for a new one");
            startKeyExchange(person.nick);
        }
    } else if (IrcLinks::hasKeys(*user)) {
        startKeyExchange(person.nick);
    }
}

std::string IrcBot::userOf(Person &person) {
    for (bool isSecond = false;; isSecond = true) {
        if (person.user.empty()) {
            if (isSecond || Clock::now() < person.nextLookup) {
                return "";
            }
            lookUp(person);
            isSecond = true;
            if (person.user.empty()) {
                return "";
            }
        }
        std::optional<User> user = _master.accounts.user(person.user);
        if (user && IrcLinks::maskOf(*user, _config->botName) == person.linkedMask) {
            return user->isDeleted() || AccountRules::isExpired(*user) ? "" : user->name;
        }
        person.user.clear(); // the link is over, but there can be another one
        person.nextLookup = {};
        if (isSecond) {
            return "";
        }
        lookUp(person);
    }
}

void IrcBot::link(const std::string &nick, const std::string &user) {
    Lock lock(_mutex);
    const auto now = Clock::now();
    std::erase_if(_pending, [&](const auto &entry) { return entry.second.end <= now; });
    _pending[nick] = {user, now + WAIT_FOR_NICK};
    queue("WHOIS " + nick);
}

void IrcBot::lookAgain(const std::string &nick) {
    Lock lock(_mutex);
    if (auto person = _people.find(nick); person != _people.end()) {
        person->second.nextLookup = {};
    }
}

void IrcBot::forget(const std::string &user) {
    Lock lock(_mutex);
    std::erase_if(_people, [&](const auto &entry) { return entry.second.user == user; });
}

// ---- commands ----

void IrcBot::handleCommand(const IrcLine &line, const std::string &channel, const std::string &text) {
    const size_t space = std::min(text.find(' '), text.size());
    Command command{text.substr(0, space), trim(text.substr(space)), channel, line.nick, maskOf(line), {}};
    std::transform(command.name.begin(), command.name.end(), command.name.begin(), [](unsigned char c) {
        return char(toupper(c));
    });
    auto block = _commands->find(command.name);
    if (block == _commands->end()) {
        return;
    }
    auto wordsOf = [&](const std::string &key) {
        auto value = block->second.find(key);
        return plugin::Request{{}, value == block->second.end() ? "" : value->second, {}, {}, {}}.words();
    };
    const std::vector<std::string> inputs = wordsOf("input");
    if (std::none_of(inputs.begin(), inputs.end(), [&](const std::string &input) {
            return equalsIgnoreCase(input, "all") || equalsIgnoreCase(input, channel.empty() ? "private" : "public")
                    || equalsIgnoreCase(input, channel);
        })) {
        return;
    }
    if (channel.empty()) { // strangers have a few commands only
        const std::string who = limitKey(line.host), what = "private commands from users without a linked ftp user";
        Person *sender = known(line.nick, command.mask);
        bool isLinked = sender && !userOf(*sender).empty();
        if (!isLinked && !_commandLimit.refuses(who)) {
            isLinked = !userOf(person(line.nick, command.mask)).empty();
        }
        if (!isLinked && !isAllowed(_commandLimit, what, who, line.nick)) {
            return;
        }
    }
    const std::string source = channel.empty() ? line.nick : channel;
    auto add = [&](const std::string &output) {
        if (std::find(command.outputs.begin(), command.outputs.end(), output) == command.outputs.end()) {
            command.outputs.push_back(output);
        }
    };
    for (const std::string &output : wordsOf("output")) {
        if (equalsIgnoreCase(output, "source")) {
            add(source);
        } else if (equalsIgnoreCase(output, "private")) {
            add(line.nick);
        } else {
            for (const IrcChannel &known : _config->channels) {
                if (equalsIgnoreCase(output, "public") || equalsIgnoreCase(output, known.name)) {
                    add(known.name);
                }
            }
        }
    }
    if (command.outputs.empty()) {
        return;
    }
    person(line.nick, command.mask).commands++;
    const size_t busy = _running + _waiting.size();
    if (busy >= (_config->queuesCommands ? MOST_WAITING : _config->mostCommands)) {
        person(line.nick, command.mask).commands--;
        sayLocked(source, "All command threads are busy, please wait and try again later");
        return;
    }
    if (_workers.size() < _config->mostCommands && busy >= _workers.size()) {
        _workers.emplace_back([this] { work(); });
    }
    _waiting.push_back(std::move(command));
    _hasWork.notify_one();
}

void IrcBot::work() {
    std::unique_lock lock(_mutex);
    for (;;) {
        _hasWork.wait(lock, [&] { return _isStopping || !_waiting.empty(); });
        if (_isStopping) {
            return;
        }
        Command command = std::move(_waiting.front());
        _waiting.pop_front();
        _running++;
        lock.unlock();
        run(command);
        lock.lock();
        _running--;
        if (auto person = _people.find(command.nick); person != _people.end() && person->second.commands) {
            person->second.commands--;
        }
    }
}

void IrcBot::run(const Command &command) {
    std::string user;
    std::shared_ptr<const CommandBlocks> blocks;
    {
        Lock lock(_mutex);
        user = userOf(person(command.nick, command.mask));
        blocks = _commands;
    }
    BotSession session(*this, user, command.nick, command.mask, command.outputs);
    {
        Lock lock(_mutex);
        session.isStopped = _isStopping;
        _sessions.insert(&session);
    }
    Call call{_master, session, command.name, command.argument, user};
    std::optional<Reply> reply = _master.commands.run(call, *blocks);
    {
        Lock lock(_mutex);
        _sessions.erase(&session);
    }
    if (reply) {
        for (const std::string &line : reply->lines) {
            session.say(line);
        }
        if (reply->lines.empty()) {
            session.say(reply->text);
        }
    }
}

void IrcBot::abortCommands(const BotSession &of) {
    Lock lock(_mutex);
    for (BotSession *session : _sessions) {
        if (session != &of && session->mask == of.mask) {
            session->isStopped = true;
        }
    }
}

BotSession::BotSession(IrcBot &bot, const std::string &user, std::string nick, std::string mask,
                       std::vector<std::string> outputs)
    : Session(bot._master, 0, user), bot(bot), nick(std::move(nick)), mask(std::move(mask)),
      _outputs(std::move(outputs)) {}

std::shared_ptr<const CommandBlocks> BotSession::commandBlocks() const {
    std::lock_guard lock(bot._mutex);
    return bot._commands;
}

void BotSession::say(const std::string &text) {
    for (const std::string &output : _outputs) {
        bot.say(output, text);
    }
}

/** The lines without the numbers of FTP. */
void BotSession::printText(const std::string &text) {
    for (std::string line : split(text, '\n')) {
        std::erase(line, '\r');
        if (line.size() >= 4 && line.find_first_not_of("0123456789") == 3 && (line[3] == '-' || line[3] == ' ')) {
            line.erase(0, line.compare(3, 2, "- ") == 0 ? 5 : 4);
        }
        say(line);
    }
}

} // namespace drftpd
