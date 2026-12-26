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
#pragma once

#include "botconfig.h"
#include "connection.h"
#include "limits.h"
#include "session.h"
#include "text.h"

#include <atomic>
#include <condition_variable>
#include <functional>
#include <memory>
#include <mutex>
#include <set>
#include <thread>

namespace drftpd {

class BotSession;

/** What the users have for their nicks: "bot|nick!login@host" and "bot|key|mode", one for each bot. */
struct IrcLinks {
    static std::string maskOf(const User &user, const std::string &bot);
    static void setMask(User &user, const std::string &bot, const std::string &mask);
    static void clearMasks(User &user);
    static std::string keyOf(const User &user, const std::string &bot); // key|mode
    static void setKey(User &user, const std::string &bot, const std::string &key);
    static bool hasKeys(const User &user); // of any bot, or has had one
};

/**
 * One bot. It has a thread for the connection, which it opens again whenever it ends, and a few that run the commands
 * of the users. All functions can be called from any thread.
 */
class IrcBot {
public:
    using Config = std::shared_ptr<const BotConfig>;

    /** The commands are those of config/commands/irc or a directory in it. */
    IrcBot(Master &master, BotConfig config, std::shared_ptr<const CommandBlocks> commands);
    ~IrcBot();
    void start();
    /** Says QUIT, and ends the commands that run. */
    void stop(const std::string &reason);
    /** Joins the new channels and leaves the old ones; a new server or nick counts from the next connection on. */
    void reload(BotConfig config, std::shared_ptr<const CommandBlocks> commands);

    std::string name() const { return config()->botName; }
    Config config() const;
    std::shared_ptr<const Theme> theme() const;
    /** An IRC text, with the colors. */
    std::string format(const std::string &key, Values values) const;
    /** With the codes for colors and the like, which the values have as well. */
    static std::string fill(const std::string &text, Values values);

    // ---- SITE IRC ----
    bool isConnected() const { return _isLoggedIn; }
    void connect();
    void disconnect(const std::string &message, bool connectsAgain);
    void emptyQueue();
    void sendRaw(const std::string &line); // before all that waits

    /** To a channel or a nick, encrypted where that is configured. It waits in the queue. */
    void say(const std::string &target, const std::string &text);
    std::vector<std::string> channels() const; // those of the configuration that the bot serves
    void invite(const std::string &nick, const std::string &channel);

    // ---- users ----
    /** The next one with this nick is the user: the server tells who that is. */
    void link(const std::string &nick, const std::string &user);
    /** After a change of what the user files say about somebody. */
    void lookAgain(const std::string &nick);
    void forget(const std::string &user);

private:
    friend class BotSession;
    using Lock = std::lock_guard<std::mutex>;

    /** Somebody who has talked to the bot. */
    struct Person {
        std::string nick, mask;       // nick!login@host
        std::string user, linkedMask; // the FTP user, and the mask that it has
        std::shared_ptr<const FishKey> key;
        std::string storedKey; // key|mode, for the user file
        Clock::time_point lastSeen, nextLookup;
        int commands = 0; // that wait or run
    };
    struct Command {
        std::string name, argument, channel, nick, mask; // no channel: it was a private message
        std::vector<std::string> outputs;
    };
    struct Pending { // of link()
        std::string user;
        Clock::time_point end;
    };

    // the connection, in its thread
    void run();
    Clock::duration connectOnce();
    void serve(IrcConnection &connection);
    void sendUrgent(IrcConnection &connection);
    void loggedIn();
    void joinChannels();
    void waitFor(Clock::duration time);
    void wake();

    // what the server says; these and the next ones hold the lock
    void handle(const IrcLine &line);
    void handleNumber(const IrcLine &line);
    void handleMessage(const IrcLine &line);
    void handleCtcp(const IrcLine &line, const std::string &request);
    void handleKeyExchange(const IrcLine &line);
    void handleInvite(const IrcLine &line);
    std::optional<FishKey::Text> decrypt(const IrcLine &line, const std::string &channel);
    void gone(const std::string &nick);
    bool isInChannel(const std::string &nick) const;
    void punish(const IrcLine &line);
    void sendNow(const std::string &line);
    void queue(const std::string &line);
    void sayLocked(const std::string &target, const std::string &text);
    std::shared_ptr<const FishKey> keyOfChannel(const IrcChannel &channel) const;

    // users
    Person &person(const std::string &nick, const std::string &mask);
    Person *known(const std::string &nick, const std::string &mask);
    std::string userOf(Person &person); // empty when there is none who may log in
    void lookUp(Person &person);
    void setKey(Person &person, const std::string &storedKey);
    void startKeyExchange(const std::string &nick);
    bool isAllowed(RateLimiter &limiter, const std::string &what, const std::string &who, const std::string &nick);

    // commands
    void handleCommand(const IrcLine &line, const std::string &channel, const std::string &text);
    void work();
    void run(const Command &command);
    void abortCommands(const BotSession &of);

    Master &_master;
    std::atomic<bool> _breaks{false}, _isLoggedIn{false};
    Fd _wake[2];
    std::thread _thread;

    mutable std::mutex _mutex;
    std::condition_variable _changed;
    Config _config;
    std::shared_ptr<const CommandBlocks> _commands;
    std::shared_ptr<const Theme> _theme;
    bool _isStopping = false, _isWanted = true, _connectsNow = false;
    std::string _quitMessage;
    size_t _nextServer = 0;
    std::set<int> _withoutCertificate; // servers that did not want it, for the next attempt
    int _saslFailures = 0;

    std::string _nick, _mask;
    std::deque<std::string> _urgent, _queue;
    std::map<std::string, std::set<std::string, IgnoreCaseLess>, IgnoreCaseLess> _members; // of the channels it is in
    std::optional<Clock::time_point> _joinsAt;
    std::map<std::string, Person, IgnoreCaseLess> _people;
    std::map<std::string, Pending, IgnoreCaseLess> _pending;
    Exchanges _exchanges;

    std::vector<std::thread> _workers;
    size_t _running = 0;
    std::deque<Command> _waiting;
    std::set<BotSession *> _sessions;
    std::condition_variable _hasWork;

    // requests of strangers, and of those who are linked to a user
    using Ms = std::chrono::milliseconds;
    RateLimiter _ctcpLimit{5, Ms(3000), 4, Ms(10000)};
    RateLimiter _exchangeLimit{10, Ms(5000), 3, Ms(20000)}, _linkedExchangeLimit{100, Ms(1000), 3, Ms(20000)};
    RateLimiter _hintLimit{5, Ms(5000), 3, Ms(20000)}, _linkedHintLimit{100, Ms(1000), 3, Ms(20000)};
    RateLimiter _inviteLimit{100, Ms(1000), 3, Ms(10000)};
    RateLimiter _commandLimit{20, Ms(1000), 5, Ms(5000)};
};

/** The session of a command from IRC. */
class BotSession : public Session {
public:
    BotSession(IrcBot &bot, const std::string &user, std::string nick, std::string mask, std::vector<std::string> outputs);

    IrcBot &bot;
    const std::string nick, mask;

    bool isEncrypted() const override { return bot.config()->usesBlowfish; }
    void printText(const std::string &text) override;
    std::string format(const std::string &key, const Values &values) const override { return bot.format(key, values); }
    bool isAborted() const override { return isStopped; }
    bool shouldStop() override { return isStopped; }
    std::shared_ptr<const CommandBlocks> commandBlocks() const override;
    void abortOthers() override { bot.abortCommands(*this); }
    void say(const std::string &text);

    std::atomic<bool> isStopped{false};

private:
    const std::vector<std::string> _outputs;
};

} // namespace drftpd
