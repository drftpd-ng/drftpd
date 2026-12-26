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
#include "accountrules.h"

#include "master.h"

#include <algorithm>
#include <cstring>
#include <ctime>
#include <sstream>

namespace drftpd {

static const std::string EXPIRED_CLASS = "org.drftpd.master.commands.usermanagement.expireduser.metadata.ExpiredUserData";
static const std::string NOTES_CLASS = "org.drftpd.master.commands.usermanagement.notes.metadata.NotesData";
static constexpr const char *SPECIAL = "!@#$%^&*(){}`~-_=+\\[]/?.,><:;";

// ---- the files ----

std::shared_ptr<const AccountRules> AccountRules::load() {
    auto rules = std::make_shared<AccountRules>(*parse(loadConfigFile("securepass.conf"),
                                                       loadConfigFile("ipsecurity.conf")));
    Properties expired = Properties::loadConfig("expireduser.conf");
    rules->_deletesExpired = expired.isTrue("delete", false);
    rules->_purgesExpired = expired.isTrue("purge", false);
    std::istringstream groups(expired.get("chgrp", ""));
    for (std::string group; groups >> group;) {
        rules->_toggledGroups.push_back(group);
    }
    std::istringstream(expired.get("setgrp", "")) >> rules->_expiredGroup;
    return rules;
}

struct RuleLine {
    std::vector<std::string> fields;
    Permission permission;

    int number(size_t field) const {
        int64_t value = parseLong(fields[field]);
        if (value < 0 || value > 1000000) {
            throw std::invalid_argument("out of range");
        }
        return int(value);
    }
};

/** Calls read for each line that begins with the keyword, and has this many fields and a permission after it. */
static void readLines(const std::string &text, const std::string &file, const std::string &keyword, size_t fields,
                      const std::function<void(const RuleLine &)> &read) {
    std::istringstream lines(text);
    int number = 0;
    for (std::string line; std::getline(lines, line);) {
        number++;
        std::istringstream in(line);
        std::string word;
        if (!(in >> word) || word != keyword) {
            continue;
        }
        RuleLine rule;
        while (rule.fields.size() < fields && in >> word) {
            rule.fields.push_back(word);
        }
        std::string who;
        std::getline(in, who);
        try {
            if (trim(who).empty()) {
                throw std::invalid_argument("too short");
            }
            rule.permission = Permission(trim(who));
            read(rule);
        } catch (const std::invalid_argument &) {
            throw std::runtime_error("Line " + std::to_string(number) + " of " + file + " is not valid: " + trim(line));
        }
    }
}

std::shared_ptr<const AccountRules> AccountRules::parse(const std::string &securepass, const std::string &ipsecurity) {
    auto rules = std::make_shared<AccountRules>();
    readLines(securepass, "securepass.conf", "securepass", 5, [&](const RuleLine &line) {
        rules->_passwords.push_back({line.number(0), line.number(1), line.number(2), line.number(3), line.number(4),
                                     line.permission});
    });
    readLines(ipsecurity, "ipsecurity.conf", "ipsecurity", 4, [&](const RuleLine &line) {
        MaskRule rule{line.number(0) == 1, line.number(2) == 1, false, split(line.fields[1], '.'), 0,
                      size_t(line.number(3)), line.permission};
        if (!rule.isHostName && rule.octets.size() != 4) {
            throw std::invalid_argument("octets");
        }
        rules->_masks.push_back(std::move(rule));
    });
    readLines(ipsecurity, "ipsecurity.conf", "ipsecurity6", 3, [&](const RuleLine &line) {
        MaskRule rule{line.number(0) == 1, false, true, {}, line.number(1), size_t(line.number(2)), line.permission};
        if (rule.groups < 1 || rule.groups > 8) {
            throw std::invalid_argument("groups");
        }
        rules->_masks.push_back(std::move(rule));
    });
    return rules;
}

bool AccountRules::applies(const Permission &permission, const User *user, const Accounts &accounts) {
    return user ? permission.allows(user, accounts) : permission.isForAll();
}

// ---- passwords ----

bool AccountRules::allowsPassword(const std::string &password, const User *user, const Accounts &accounts) const {
    int length = 0, lower = 0, upper = 0, digits = 0, special = 0;
    for (char c : password) {
        length += (c & 0xc0) != 0x80; // not the later bytes of a character
        lower += c >= 'a' && c <= 'z';
        upper += c >= 'A' && c <= 'Z';
        digits += c >= '0' && c <= '9';
        special += c != 0 && std::strchr(SPECIAL, c) != nullptr;
    }
    return std::all_of(_passwords.begin(), _passwords.end(), [&](const PasswordRule &rule) {
        return !applies(rule.permission, user, accounts) || (length >= rule.length && lower >= rule.lower
                && upper >= rule.upper && digits >= rule.digits && special >= rule.special);
    });
}

std::string AccountRules::passwordRules(const User *user, const Accounts &accounts) const {
    std::string text = "Unable to add PASSWORD, must conform to following specs:\n"
                       "| Length | Upper Case | Lower Case | Numeric | Special Char |";
    for (const PasswordRule &rule : _passwords) {
        if (applies(rule.permission, user, accounts)) {
            text += "\n";
            const std::pair<const char *, int> parts[] = {{"LN", rule.length}, {"UC", rule.upper}, {"LC", rule.lower},
                    {"NUM", rule.digits}, {"SP", rule.special}};
            for (const auto &[name, count] : parts) {
                text += count > 0 ? std::string(" | ") + name + " = " + std::to_string(count) + " " : "";
            }
            text += " |";
        }
    }
    return text;
}

// ---- masks ----

/** How many bits of an IPv4 address the rule wants. */
static int bitsOf(const std::vector<std::string> &octets) {
    int bits = 0;
    for (size_t i = 0; i < octets.size(); i++) {
        bits = octets[i] == "*" ? bits : 8 * int(i + 1);
    }
    return bits;
}

/** How many groups of an IPv6 address the mask gives; -1 for a mask of another form. */
static int groupsOf(const std::string &host) {
    if (size_t slash = host.find('/'); slash != std::string::npos) {
        return int(parseLong(host.substr(slash + 1)) / 16);
    }
    if (host.find_first_of("*?[") == std::string::npos) {
        std::optional<Address> address = Address::parse(host);
        return address && address->isV6() ? 8 : -1;
    }
    if (!host.ends_with(":*")) {
        return -1;
    }
    std::vector<std::string> groups = split(host.substr(0, host.size() - 2), ':');
    bool isValid = groups.size() <= 7 && std::all_of(groups.begin(), groups.end(), [](const std::string &group) {
        return !group.empty() && group.size() <= 4
                && group.find_first_not_of("0123456789abcdefABCDEF") == std::string::npos;
    });
    return isValid ? int(groups.size()) : -1;
}

bool AccountRules::MaskRule::allows(const std::string &host) const {
    if (host.find(':') != std::string::npos) {
        return isV6 && groupsOf(host) >= groups;
    }
    if (isV6) {
        return false;
    }
    if (size_t slash = host.find('/'); slash != std::string::npos) {
        return !isHostName && parseLong(host.substr(slash + 1)) >= bitsOf(octets);
    }
    std::vector<std::string> parts = split(host, '.');
    if (parts.size() > octets.size()) {
        return false;
    }
    for (size_t i = 0; i < octets.size(); i++) {
        if (octets[i] == "*") {
            continue;
        }
        if (i >= parts.size() || parts[i] == "*") {
            return false;
        }
        if (!isHostName && (parts[i].empty() || parts[i].size() > 3
                            || parts[i].find_first_not_of("0123456789") != std::string::npos)) {
            return false;
        }
    }
    return true;
}

bool AccountRules::allowsMask(const HostMask &mask, size_t existing, const User *user, const Accounts &accounts) const {
    return rangeError(mask.host).empty() && std::any_of(_masks.begin(), _masks.end(), [&](const MaskRule &rule) {
        return applies(rule.permission, user, accounts) && (rule.maxMasks == 0 || existing < rule.maxMasks)
                && (!rule.needsIdent || mask.needsIdent()) && rule.allows(mask.host);
    });
}

std::string AccountRules::maskRules(const User *user, const Accounts &accounts) const {
    std::string text = "Unable to add IP, must be of the following form(s):";
    size_t most = 0;
    for (const MaskRule &rule : _masks) {
        if (!applies(rule.permission, user, accounts)) {
            continue;
        }
        text += rule.needsIdent ? "\nident@" : "\n*@";
        if (rule.isV6 && rule.groups == 8) {
            text += "XXXX:XXXX:XXXX:XXXX:XXXX:XXXX:XXXX:XXXX (a full IPv6 address)";
        } else if (rule.isV6) {
            for (int i = 0; i < rule.groups; i++) {
                text += "XXXX:";
            }
            text += "* (at least " + std::to_string(rule.groups) + " groups of an IPv6 address, or a network range, /"
                    + std::to_string(rule.groups * 16) + " to /128)";
        } else {
            for (size_t i = 0; i < rule.octets.size(); i++) {
                text += (i ? "." : "") + rule.octets[i];
            }
            if (rule.isHostName) {
                text += " - (Replace X's with ispprovider.com)";
            } else if (int bits = bitsOf(rule.octets); bits < 32) {
                text += " (or an IPv4 network range, /" + std::to_string(bits) + " to /32)";
            }
        }
        most = rule.maxMasks ? rule.maxMasks : most;
    }
    return text + (most ? "\nAccount restricted to " + std::to_string(most) + " IP(s)" : "");
}

std::string AccountRules::rangeError(const std::string &host) {
    size_t slash = host.find('/');
    if (slash == std::string::npos) {
        return "";
    }
    std::string start = "Invalid network range " + host + ": ", literal = host.substr(0, slash),
                prefix = host.substr(slash + 1);
    std::optional<Address> address = Address::parse(literal);
    if (!address) {
        return start + "'" + literal + "' is not an IPv4 or IPv6 address";
    }
    if (!address->isV6() && literal.find(':') != std::string::npos) {
        return start + "write IPv4-mapped addresses as IPv4";
    }
    int most = address->isV6() ? 128 : 32;
    if (prefix.empty() || prefix.size() > 3 || prefix.find_first_not_of("0123456789") != std::string::npos
            || parseLong(prefix) > most) {
        return start + "the prefix length must be 0 to " + std::to_string(most) + " for "
                + (address->isV6() ? "IPv6" : "IPv4");
    }
    return "";
}

// ---- the end of an account, and notes ----

std::optional<int64_t> AccountRules::expires(const User &user) {
    const Json *date = user.data.find(EXPIRED_CLASS, "expires");
    return date ? std::optional(date->number()) : std::nullopt;
}

bool AccountRules::isExpired(const User &user) {
    std::optional<int64_t> end = expires(user);
    return end && *end < nowMillis();
}

std::vector<std::string> AccountRules::notes(const User &user) {
    std::vector<std::string> notes;
    if (const Json *data = user.data.find(NOTES_CLASS, "notes")) {
        if (const Json *list = data->find("_notes")) {
            for (const Json &note : list->items()) {
                notes.push_back(note.text());
            }
        }
    }
    return notes;
}

static bool isGroup(const Accounts &accounts, const std::string &name) {
    bool exists = accounts.group(name).has_value();
    if (!exists) {
        logError("There is no group " + name + ", which expireduser.conf names");
    }
    return exists;
}

void AccountRules::treatExpired(Accounts &accounts) const {
    std::vector<std::string> toggled = _toggledGroups;
    std::erase_if(toggled, [&](const std::string &group) { return !isGroup(accounts, group); });
    std::string primary = !_expiredGroup.empty() && isGroup(accounts, _expiredGroup) ? _expiredGroup : "";
    for (const User &user : accounts.users()) {
        if (!isExpired(user)) {
            continue;
        }
        logInfo("The account of '" + user.name + "' has expired");
        if (_purgesExpired) {
            accounts.setDeleted(user.name, true);
            accounts.removeUser(user.name);
            continue;
        }
        if (_deletesExpired) {
            accounts.setDeleted(user.name, true);
        }
        accounts.update(user.name, [&](User &u) {
            for (const std::string &group : toggled) {
                if (!std::erase(u.groups, group) && u.group != group) {
                    u.groups.push_back(group);
                }
            }
            u.group = primary.empty() ? u.group : primary;
        });
    }
}

// ---- the commands ----

namespace {

/** The password is the word at this place, and the user the one at the other; -1: a new one. */
std::optional<Reply> checkPassword(Call &call, size_t passwordAt, int userAt) {
    std::vector<std::string> words = call.words();
    if (words.size() <= passwordAt) {
        return std::nullopt;
    }
    std::optional<User> user;
    if (userAt >= 0 && !(user = call.master.accounts.user(words[size_t(userAt)]))) {
        return std::nullopt; // the command says so
    }
    auto rules = call.master.accountRules();
    const User *known = user ? &*user : nullptr;
    if (rules->allowsPassword(words[passwordAt], known, call.master.accounts)) {
        return std::nullopt;
    }
    return replies::ok().add(rules->passwordRules(known, call.master.accounts));
}

/** The masks begin at this word. */
std::optional<Reply> checkMasks(Call &call, size_t from, bool isNewUser) {
    std::vector<std::string> words = call.words();
    std::optional<User> user;
    if (words.size() <= from || (!isNewUser && !(user = call.master.accounts.user(words[0])))) {
        return std::nullopt;
    }
    auto rules = call.master.accountRules();
    const User *known = user ? &*user : nullptr;
    size_t existing = user ? user->masks.size() : 0;
    for (size_t i = from; i < words.size(); i++) {
        std::erase(words[i], ',');
        HostMask mask = HostMask::parse(words[i]);
        if (std::string error = AccountRules::rangeError(mask.host); !error.empty()) {
            return Reply(501, error);
        }
        if (mask.host != "127.0.0.1" && mask.host != "::1"
                && !rules->allowsMask(mask, existing + i - from, known, call.master.accounts)) {
            return replies::ok().add(rules->maskRules(known, call.master.accounts));
        }
    }
    return std::nullopt;
}

std::optional<Reply> checkSlaveMask(Call &call) {
    std::vector<std::string> words = call.words();
    if (words.size() != 3 || !equalsIgnoreCase(words[1], "addmask")) {
        return std::nullopt;
    }
    SlavePtr slave = call.master.slaves.find(words[0]);
    if (!slave) {
        return std::nullopt;
    }
    auto rules = call.master.accountRules();
    std::erase(words[2], ',');
    HostMask mask = HostMask::parse(words[2]);
    if (std::string error = AccountRules::rangeError(mask.host); !error.empty()) {
        return Reply(501, error);
    }
    if (mask.host == "127.0.0.1" || rules->allowsMask(mask, slave->masks().size(), nullptr, call.master.accounts)) {
        return std::nullopt;
    }
    return replies::ok().add(rules->maskRules(nullptr, call.master.accounts));
}

/** The name of the user, which must be there, and what follows it. */
std::pair<std::string, std::string> userAndRest(Call &call, bool needsRest) {
    std::string argument = trim(call.required());
    size_t space = argument.find(' ');
    std::string rest = space == std::string::npos ? "" : trim(argument.substr(space));
    std::optional<User> user = call.master.accounts.user(argument.substr(0, space));
    if (!user || (needsRest && rest.empty())) {
        throw ImproperUsage();
    }
    return {user->name, rest};
}

Reply setExpiry(Call &call) {
    auto [name, date] = userAndRest(call, true);
    tm local{};
    const char *end = strptime(date.c_str(), "%Y-%m-%d", &local);
    if (!end || *end) {
        throw ImproperUsage();
    }
    local.tm_isdst = -1;
    int64_t millis = int64_t(mktime(&local)) * 1000;
    call.master.accounts.update(name, [&](User &user) {
        user.data.set(EXPIRED_CLASS, "expires", Json::boxed("date", std::to_string(millis)));
    });
    return {200, "Set Expiry Date For '" + name + "'"};
}

Reply removeExpiry(Call &call) {
    std::string name = userAndRest(call, false).first;
    call.master.accounts.update(name, [](User &user) { user.data.remove(EXPIRED_CLASS, "expires"); });
    return {200, "Removed Expiry Date For '" + name + "'"};
}

void storeNotes(User &user, const std::vector<std::string> &notes) {
    Json data = Json::object(NOTES_CLASS);
    data.set("_notes", Json::collection("java.util.ArrayList", {notes.begin(), notes.end()}));
    user.data.set(NOTES_CLASS, "notes", data);
}

Reply addNote(Call &call) {
    auto [name, note] = userAndRest(call, true);
    call.master.accounts.update(name, [&, text = note](User &user) {
        std::vector<std::string> notes = AccountRules::notes(user);
        notes.push_back(text);
        storeNotes(user, notes);
    });
    return {200, "Note Added"};
}

Reply deleteNote(Call &call) {
    auto [name, text] = userAndRest(call, true);
    int64_t number = 0;
    try {
        number = parseLong(text);
    } catch (const std::invalid_argument &) {
    }
    if (number <= 0) {
        throw ImproperUsage();
    }
    Reply reply(200, "Note Removed");
    call.master.accounts.update(name, [&](User &user) {
        std::vector<std::string> notes = AccountRules::notes(user);
        if (!user.data.find(NOTES_CLASS, "notes")) {
            reply = Reply(200, "No Notes For User");
        } else if (number > int64_t(notes.size())) {
            reply = Reply(500, "Invalid note number, user has " + std::to_string(notes.size()) + " notes");
        } else {
            notes.erase(notes.begin() + number - 1);
            storeNotes(user, notes);
        }
    });
    return reply;
}

} // namespace

void addAccountRuleCommands(Commands &commands) {
    commands.add("ExpiredUser.doSITE_SETEXPIRE", setExpiry);
    commands.add("ExpiredUser.doSITE_REMOVEEXPIRE", removeExpiry);
    commands.add("Notes.doSITE_ADDNOTE", addNote);
    commands.add("Notes.doSITE_DELNOTE", deleteNote);
    commands.before("SITE CHPASS", 100, [](Call &call) { return checkPassword(call, 1, 0); });
    commands.before("SITE ADDUSER", 100, [](Call &call) { return checkPassword(call, 1, -1); });
    commands.before("SITE GADDUSER", 100, [](Call &call) { return checkPassword(call, 2, -1); });
    commands.before("SITE PASSWD", 100, [](Call &call) -> std::optional<Reply> {
        User self = call.account();
        auto rules = call.master.accountRules();
        if (call.argument.empty() || rules->allowsPassword(call.argument, &self, call.master.accounts)) {
            return std::nullopt;
        }
        return replies::ok().add(rules->passwordRules(&self, call.master.accounts));
    });
    commands.before("SITE ADDIP", 100, [](Call &call) { return checkMasks(call, 1, false); });
    commands.before("SITE ADDUSER", 100, [](Call &call) { return checkMasks(call, 2, true); });
    commands.before("SITE GADDUSER", 100, [](Call &call) { return checkMasks(call, 3, true); });
    commands.before("SITE SLAVE", 100, checkSlaveMask);
}

} // namespace drftpd
