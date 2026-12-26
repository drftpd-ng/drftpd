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

#include "slaves.h"
#include "text.h"
#include "util.h"
#include "vfs.h"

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

/** A transfer that has ended, well or not. */
struct FinishedTransfer {
    std::string path; // the file may be deleted by now
    std::string slave;
    int64_t bytes = 0, millis = 0;
    int64_t checksum = 0; // of what was transferred; 0 when it is not known
    bool resumed = false; // that is only a part of the file then
    bool tooSlow = false; // ended because it was below the minimum speed
    Vfs::Ref file = nullptr;
};

struct Call {
    Master &master;
    Session &session;
    std::string name;     // in upper case, "SITE NUKE" also when it was !nuke on IRC
    std::string argument; // empty when there was none
    std::string user;     // who is logged in, or empty
    std::map<std::string, std::string> settings = {};
    int64_t minSpeed = 0, maxSpeed = 0; // of a transfer, bytes per second
    // For what runs after the command:
    std::optional<FinishedTransfer> transfer = {}; // STOR and RETR, when it has started
    std::vector<Entry> removed = {};               // DELE and SITE WIPE
    std::string released = {};                     // SITE PRE: where the release is now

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
    /** What a block lacks, or nothing. */
    static std::string problemOf(const std::map<std::string, std::string> &block);
    /** Whether there is code for the command. */
    bool isAvailable(const std::map<std::string, std::string> &block) const;

    std::optional<Reply> run(Call &call) const { return run(call, *blocks()); }
    /** The same with the blocks of config/commands/irc, for example. The hooks of the FTP command run, too. */
    std::optional<Reply> run(Call &call, const CommandBlocks &blocks) const;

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
    std::string nameWithHandler(const std::string &handler, const std::string &fallback) const;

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

/** Takes the credits and the statistics of the upload back; false when there is no such user any more. */
bool revokeUpload(Master &master, const Entry &file);

/** How full and how busy a slave is, for texts. */
Values statusValues(Master &master, const SlaveStatus &status);

void addFileCommands(Commands &commands);
void addTransferCommands(Commands &commands);
void addListCommands(Commands &commands);
void addLoginCommands(Commands &commands);
void addSiteCommands(Commands &commands);
void addUserCommands(Commands &commands);
void addSlaveCommands(Commands &commands);
void addNukeCommands(Commands &commands);
void addStatsCommands(Commands &commands);
void addStatusCommands(Commands &commands);
void addAccountRuleCommands(Commands &commands);

} // namespace drftpd
