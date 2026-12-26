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

#include "accounts.h"
#include "pattern.h"

#include <memory>
#include <optional>

/** perms.conf: who may do what, and where. */
namespace drftpd {

/** Whom a line is for: "*", "%", "-user", "=group", "=gadmin", each also with "!". The first match decides. */
class Permission {
public:
    Permission() = default;
    explicit Permission(std::vector<std::string> tokens) : _tokens(std::move(tokens)) {}
    explicit Permission(const std::string &text);

    bool allows(const User *user, const Accounts &accounts) const; // null: not logged in
    bool empty() const { return _tokens.empty(); }
    bool isForAll() const { return _tokens == std::vector<std::string>{"*"}; }

private:
    std::vector<std::string> _tokens;
};

struct Decision {
    bool allowed;
    std::string reason; // of the line that denied it, often empty
    explicit operator bool() const { return allowed; }
};

/** One reading of perms.conf. It does not change: a reload makes a new one. */
class Permissions {
public:
    /** Throws std::runtime_error when a line is invalid. */
    static std::shared_ptr<const Permissions> parse(const std::string &text, const std::string &fileName);
    static std::shared_ptr<const Permissions> load(); // config/perms.conf

    /** upload, download, makedir, delete, deleteown, rename, renameown, wipe */
    Decision check(const std::string &type, const User &user, const Accounts &accounts, const std::string &path,
                   bool isDirectory) const;
    /** Whether privpath hides the path, or a directory that it is in. */
    bool isHidden(const User *user, const Accounts &accounts, const std::string &path, bool isDirectory) const;
    /** hideinwho, nostatsup and the like: the first line for the path decides. */
    bool checkPath(const std::string &directive, const User *user, const Accounts &accounts,
                   const std::string &directory, bool withoutLine = false) const;
    /** userrejectsecure, denydiruncrypted and the like: false when it is not in the file. */
    bool checkUser(const std::string &directive, const User *user, const Accounts &accounts) const;

    /** The factor for the credits that a transfer costs or gives. */
    double creditLoss(const User &user, const Accounts &accounts, const std::string &directory) const;
    double creditGain(const User &user, const Accounts &accounts, const std::string &directory) const;
    /** The bytes and period of the first credit limit that the user has used up. */
    std::optional<std::string> usedUpLimit(const User &user, const Accounts &accounts, const std::string &directory,
                                           bool upload) const;
    /** The texts of msgpath for the directory. */
    std::vector<std::string> messages(const User &user, const Accounts &accounts, const std::string &directory) const;

    std::string loginPrompt, denyReason;
    int maxUsers = 1, maxExempt = 0;
    std::string pasvAddress;
    int minPort = 0, maxPort = 0;
    bool hideIps = true;
    std::vector<Address> bouncers;
    Permission hiddenInStats;
    std::optional<Permission> allowConnections, exempt;

private:
    struct Rule {
        Pattern pattern;
        Permission permission;
        std::string reason;
        double ratio = 1;
        bool upload = false;
        TransferCounts::Period period = TransferCounts::All;
        int64_t bytes = 0;
    };
    struct Message {
        std::string path, text;
        Permission permission;
    };
    void readLine(const std::string &line);
    const Rule *findRule(const std::string &directive, const std::string &path) const;
    /** The regular expressions of the "ex" lines come first. */
    const Rule *ruleFor(const std::string &type, const std::string &path, bool isDirectory) const;
    bool isHiddenItself(const User *user, const Accounts &accounts, const std::string &path, bool isDirectory) const;

    std::map<std::string, std::vector<Rule>> _rules;
    std::map<std::string, Permission> _users;
    std::vector<Message> _messages;
};

} // namespace drftpd
