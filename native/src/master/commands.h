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

#include "util.h"

#include "drftpd/plugin.h"

#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <vector>

/** The commands that users send: which there are, who may use them and what runs before and after them. */
namespace drftpd {

class Master;
class Session;
struct User;

using plugin::ImproperUsage;
using plugin::Reply;

/** The blocks of config/commands/ftp by the name of the command, in upper case. */
using CommandBlocks = std::map<std::string, std::map<std::string, std::string>>;
/** From each .conf of the directory, or its .dist. Throws std::runtime_error. */
CommandBlocks loadCommandBlocks(const std::string &directory);

struct Call {
    Master &master;
    Session &session;
    std::string name;     // in upper case
    std::string argument; // empty when there was none
    std::string user;     // who is logged in, or empty
    std::map<std::string, std::string> settings = {};
    int64_t minSpeed = 0, maxSpeed = 0; // of a transfer, bytes per second

    const std::string &required() const; // the argument; throws ImproperUsage without one
    std::vector<std::string> words() const;
    std::string setting(const std::string &key, const std::string &fallback) const;
    User account() const; // throws std::runtime_error when nobody is logged in
    plugin::Request request() const;
};

class Commands {
public:
    /** Nothing: it has replied itself. */
    using Handler = std::function<std::optional<Reply>(Call &)>;
    using Before = std::function<std::optional<Reply>(Call &)>;
    using After = std::function<void(Call &, Reply &)>;

    void add(const std::string &name, Handler handler) { _handlers[name] = std::move(handler); }
    void before(const std::string &command, int priority, Before hook);
    void after(const std::string &command, int priority, After hook);

    /** Uses these blocks from now on. */
    void configure(CommandBlocks blocks);
    std::shared_ptr<const CommandBlocks> blocks() const;
    /** Whether there is code for the command. */
    bool isAvailable(const std::string &command) const;

    std::optional<Reply> run(Call &call) const;

private:
    template<typename Hook> struct Hooks {
        struct Item {
            std::string command;
            int priority;
            Hook hook;
            bool isFor(const std::string &name) const { return command == "*" || command == name; }
        };
        std::vector<Item> items; // in the order in which they run
        void add(const std::string &command, int priority, Hook hook);
    };
    static std::string handlerOf(const std::map<std::string, std::string> &block);

    std::map<std::string, Handler> _handlers;
    Hooks<Before> _before;
    Hooks<After> _after;
    mutable std::mutex _mutex;
    std::shared_ptr<const CommandBlocks> _blocks = std::make_shared<CommandBlocks>();
};

/** Replies that many commands use. */
namespace replies {
Reply ok();           // 200
Reply syntaxError();  // 501
Reply badSequence();  // 503
Reply badParameter(); // 504
Reply denied(const std::string &reason = "", int code = 530);
Reply unavailable();  // 550, a file
Reply badName();      // 553
Reply exists();       // 553
Reply noSlave();      // 450
}

void addFileCommands(Commands &commands);
void addTransferCommands(Commands &commands);
void addListCommands(Commands &commands);
void addLoginCommands(Commands &commands);
void addSiteCommands(Commands &commands);
void addUserCommands(Commands &commands);
void addSlaveCommands(Commands &commands);

} // namespace drftpd
