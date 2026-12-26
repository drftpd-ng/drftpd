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
#include "commands.h"

#include "json.h"
#include "master.h"
#include "text.h"

#include <algorithm>
#include <filesystem>

namespace drftpd {

namespace {

std::string upper(std::string text) {
    std::transform(text.begin(), text.end(), text.begin(), [](char c) { return c >= 'a' && c <= 'z' ? c - 32 : c; });
    return text;
}

void readBlocks(const std::string &file, CommandBlocks &blocks) {
    std::map<std::string, std::string> *block = nullptr;
    int number = 0;
    auto fail = [&](const std::string &what) {
        throw std::runtime_error(what + " on line " + std::to_string(number) + " of " + file);
    };
    for (const std::string &raw : split(readFile(file), '\n')) {
        number++;
        std::string line = trim(raw);
        if (line.empty() || line[0] == '#' || (!block && line.rfind("skip", 0) == 0)) {
            continue;
        }
        if (!block) {
            if (line.back() != '{') {
                fail("Expected a command and \"{\"");
            }
            std::string name = upper(trim(line.substr(0, line.size() - 1)));
            if (blocks.count(name)) {
                fail(name + " is defined a second time");
            }
            block = &blocks[name];
        } else if (line == "}") {
            block = nullptr;
        } else {
            size_t space = line.find_first_of(" \t");
            if (space == std::string::npos) {
                fail("Expected a name and a value");
            }
            std::string &value = (*block)[line.substr(0, space)];
            value += (value.empty() ? "" : "\n") + trim(line.substr(space));
        }
    }
    if (block) {
        fail("Expected \"}\"");
    }
}

} // namespace

CommandBlocks loadCommandBlocks(const std::string &directory) {
    std::vector<std::string> files;
    std::error_code error;
    for (const auto &entry : std::filesystem::recursive_directory_iterator(directory, error)) {
        files.push_back(entry.path().string());
    }
    if (error) {
        throw std::runtime_error("Cannot read " + directory + ": " + error.message());
    }
    std::sort(files.begin(), files.end());
    CommandBlocks blocks;
    for (const std::string &file : files) {
        auto endsWith = [&](const std::string &end) {
            return file.size() > end.size() && file.compare(file.size() - end.size(), end.size(), end) == 0;
        };
        if (endsWith(".conf") || (endsWith(".conf.dist") && !std::filesystem::exists(file.substr(0, file.size() - 5)))) {
            readBlocks(file, blocks);
        }
    }
    return blocks;
}

// ---- a call ----

const std::string &Call::required() const {
    if (argument.empty()) {
        throw ImproperUsage();
    }
    return argument;
}

std::vector<std::string> Call::words() const {
    return request().words();
}

std::string Call::setting(const std::string &key, const std::string &fallback) const {
    auto it = settings.find(key);
    return it == settings.end() ? fallback : it->second;
}

User Call::account() const {
    std::optional<User> account = user.empty() ? std::nullopt : master.accounts.user(user);
    if (!account) {
        throw std::runtime_error("The user " + user + " does not exist any more");
    }
    return *account;
}

plugin::Request Call::request() const {
    return {name, argument, user, session.directory(), settings};
}

// ---- the commands ----

template<typename Hook> void Commands::Hooks<Hook>::add(const std::string &command, int priority, Hook hook) {
    auto place = std::upper_bound(items.begin(), items.end(), priority,
                                  [](int p, const Item &item) { return p < item.priority; });
    items.insert(place, {upper(command), priority, std::move(hook)});
}

void Commands::before(const std::string &command, int priority, Before hook) {
    _before.add(command, priority, std::move(hook));
}

void Commands::after(const std::string &command, int priority, After hook) {
    _after.add(command, priority, std::move(hook));
}

/** "handler name"; the files of 5.0 have "class Dir" and "method doCWD" in place of it, some with a package before the class. */
std::string Commands::handlerOf(const std::map<std::string, std::string> &block) {
    auto handler = block.find("handler"), type = block.find("class"), method = block.find("method");
    return handler != block.end() ? handler->second
            : type != block.end() && method != block.end()
            ? type->second.substr(type->second.rfind('.') + 1) + "." + method->second : ""; // npos + 1 is 0
}

std::string Commands::problemOf(const std::map<std::string, std::string> &block) {
    return handlerOf(block).empty() ? "no handler (or a class and a method)" : block.count("perms") ? "" : "no perms";
}

void Commands::configure(CommandBlocks blocks) {
    std::string missing;
    for (const auto &[name, block] : blocks) {
        if (std::string problem = problemOf(block); !problem.empty()) {
            throw std::runtime_error("The command " + name + " has " + problem);
        }
        if (!_handlers.count(handlerOf(block))) {
            missing += (missing.empty() ? "" : ", ") + name;
        }
    }
    if (!missing.empty()) {
        logWarn("These commands are configured, but this version of the master does not have them: " + missing);
    }
    auto shared = std::make_shared<const CommandBlocks>(std::move(blocks));
    std::lock_guard lock(_mutex);
    _blocks = shared;
}

std::shared_ptr<const CommandBlocks> Commands::blocks() const {
    std::lock_guard lock(_mutex);
    return _blocks;
}

bool Commands::isAvailable(const std::map<std::string, std::string> &block) const {
    return _handlers.count(handlerOf(block));
}

/** The FTP command that has it, best the one it was made for. */
std::string Commands::nameWithHandler(const std::string &handler, const std::string &fallback) const {
    auto all = blocks();
    auto own = all->find(fallback);
    if (own != all->end() && handlerOf(own->second) == handler) {
        return fallback;
    }
    std::string found = fallback, method = handler.substr(handler.find('.') + 1);
    for (const auto &[name, block] : *all) {
        if (handlerOf(block) == handler) {
            if (method == "do" + replaced(name, " ", "_")) {
                return name;
            }
            found = found == fallback ? name : found;
        }
    }
    return found;
}

std::optional<Reply> Commands::run(Call &call, const CommandBlocks &blocks) const {
    auto block = blocks.find(call.name);
    auto handler = block == blocks.end() ? _handlers.end() : _handlers.find(handlerOf(block->second));
    if (handler == _handlers.end()) {
        return Reply(502, "Command not implemented.");
    }
    const std::string typed = call.name;
    call.name = nameWithHandler(handler->first, typed);
    call.settings = block->second;
    try {
        std::optional<User> user = call.user.empty() ? std::nullopt : call.master.accounts.user(call.user);
        if (!Permission(call.setting("perms", "")).allows(user ? &*user : nullptr, call.master.accounts)) {
            return Reply(500, "You are not allowed to do this");
        }
        for (const auto &hook : _before.items) {
            if (hook.isFor(call.name)) {
                if (std::optional<Reply> denied = hook.hook(call)) {
                    return denied;
                }
            }
        }
    } catch (const VfsError &e) { // deleted by somebody else during the check
        logDebug("A check before " + call.name + " ended early: " + e.what());
        return replies::unavailable();
    } catch (const std::exception &e) {
        logError("A check before " + call.name + " failed: " + e.what());
        return Reply(550, "Request denied: a server check failed, see the server log");
    }
    std::optional<Reply> reply;
    try {
        reply = handler->second(call);
    } catch (const ImproperUsage &) {
        reply = replies::syntaxError();
        std::string help = call.setting("help.specific", "");
        reply->add(help.empty() ? "Bug your siteop to add help for the \"" + typed + "\" command"
                                : fillTemplate(help, {{"command", typed}}));
    } catch (const std::exception &e) {
        logError("Command " + call.name + " failed: " + e.what());
        reply = Reply(540, "Command execution failed");
    }
    Reply none(0);
    for (const auto &hook : _after.items) {
        if (hook.isFor(call.name)) {
            try {
                hook.hook(call, reply ? *reply : none);
            } catch (const VfsError &e) {
                logDebug("What runs after " + call.name + " ended early: " + e.what());
            } catch (const std::exception &e) {
                logError("What runs after " + call.name + " failed: " + e.what());
            }
        }
    }
    return reply;
}

// ---- replies ----

namespace replies {

Reply ok() {
    return {200, "Command okay"};
}

Reply syntaxError() {
    return {501, "Syntax error in parameters or arguments"};
}

Reply badSequence() {
    return {503, "Bad sequence of commands."};
}

Reply badParameter() {
    return {504, "Command not implemented for that parameter."};
}

Reply denied(const std::string &reason, int code) {
    return reason.empty() ? code == 530 ? Reply(530, "Access denied") : unavailable()
                          : Reply(code, "Access denied: " + reason);
}

Reply unavailable() {
    return {550, "Requested action not taken. File unavailable (e.g., file not found, no access)"};
}

Reply badName() {
    return {553, "Requested action not taken.  File name not allowed"};
}

Reply exists() {
    return {553, "Requested action not taken. File exists."};
}

Reply noSlave() {
    return {450, "No transfer-slave(s) available"};
}

} // namespace replies

} // namespace drftpd
