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
#include "permissions.h"

#include "version.h"
#include "vfs.h"

#include <algorithm>
#include <cstring>
#include <set>
#include <sstream>
#include <unistd.h>

namespace drftpd {

static std::vector<std::string> words(std::istream &in) {
    std::vector<std::string> list;
    std::string word;
    while (in >> word) {
        list.push_back(word);
    }
    return list;
}

static std::string lower(std::string text) {
    for (char &c : text) {
        c = char(tolower(static_cast<unsigned char>(c)));
    }
    return text;
}

Permission::Permission(const std::string &text) {
    std::istringstream in(text);
    _tokens = words(in);
}

bool Permission::allows(const User *user, const Accounts &accounts) const {
    for (std::string token : _tokens) {
        bool allow = token[0] != '!';
        if (!allow) {
            token.erase(0, 1);
        }
        bool match = false;
        if (token == "%") {
            match = !user;
        } else if (token == "*") {
            match = user;
        } else if (token[0] == '-') {
            match = user && token.substr(1) == user->name;
        } else if (token == "=gadmin") {
            match = user && accounts.isGroupAdmin(*user);
        } else if (token[0] == '=') {
            match = user && user->isMemberOf(token.substr(1));
        }
        if (match) {
            return allow;
        }
    }
    return false;
}

// ---- reading ----

static const std::set<std::string> VFS_DIRECTIVES = {"upload", "makedir", "delete", "deleteown", "rename",
        "renameown", "privpath", "download", "wipe"};
static const std::set<std::string> PATH_DIRECTIVES = {"hideinwho", "pre", "nostatsup", "nostatsdn", "deny_upfxp",
        "deny_dnfxp", "denydownload"};
static const std::set<std::string> USER_DIRECTIVES = {"userrejectsecure", "userrejectinsecure", "denydiruncrypted",
        "denydatauncrypted", "usercertrequired", "usercertlogin"};

/** The words before reason="..." and the reason, which is up to the end of the line. */
static Permission readAcl(std::vector<std::string> tokens, std::string &reason) {
    static const std::string prefix = "reason=";
    for (size_t i = 0; i < tokens.size(); i++) {
        if (lower(tokens[i]).rfind(prefix, 0) != 0) {
            continue;
        }
        std::string text = tokens[i].substr(prefix.size());
        bool aclWord = false;
        for (size_t j = i + 1; j < tokens.size(); j++) {
            text += " " + tokens[j];
            aclWord = aclWord || strchr("%*-=!", tokens[j][0]);
        }
        bool quoted = text.size() >= 2 && text.front() == '"' && text.back() == '"';
        if ((!quoted && i + 1 < tokens.size()) || aclWord) {
            logWarn("perms.conf: no deny reason read from '" + text + "'. Expected reason=\"<text>\" up to the end of "
                    "the line, or reason=<word> as the last word");
            break;
        }
        reason = trim(quoted ? text.substr(1, text.size() - 2) : text);
        for (char &c : reason) {
            c = static_cast<unsigned char>(c) < 32 ? ' ' : c;
        }
        tokens.resize(i);
        break;
    }
    return Permission(std::move(tokens));
}

void Permissions::readLine(const std::string &line) {
    std::istringstream in(line);
    std::string name;
    in >> name;
    std::string rest = trim(line.substr(line.find(name) + name.size()));
    name = lower(name);
    auto next = [&](const char *what) {
        std::string word;
        if (!(in >> word)) {
            throw std::runtime_error(std::string(what) + " is missing");
        }
        return word;
    };
    auto number = [&](const std::string &text) {
        int64_t n = parseLong(text);
        if (n < 0 || n > INT32_MAX) {
            throw std::runtime_error("invalid number " + text);
        }
        return int(n);
    };
    auto real = [](const std::string &text) {
        size_t end = 0;
        double value = std::stod(text, &end);
        if (end != text.size() || !(value >= 0 && value < 1e9)) {
            throw std::runtime_error("invalid ratio " + text);
        }
        return value;
    };

    std::string plain = name.size() > 2 && name.substr(name.size() - 2) == "ex" ? name.substr(0, name.size() - 2) : name;
    if (name == "login_prompt") {
        loginPrompt = rest;
        size_t at = loginPrompt.find("${version}");
        if (at != std::string::npos) {
            loginPrompt.replace(at, 10, std::string("DrFTPD ") + DRFTPD_VERSION);
        }
    } else if (name == "max_users") {
        maxUsers = number(next("the number of users"));
        maxExempt = number(next("the number of exempt users"));
    } else if (name == "pasv_addr") {
        pasvAddress = next("the address");
    } else if (name == "pasv_ports") {
        std::vector<std::string> range = split(next("the range"), '-');
        if (range.size() != 2) {
            throw std::runtime_error("expected two ports with a - between them");
        }
        minPort = number(range[0]);
        maxPort = number(range[1]);
        if (minPort < 1 || maxPort > 65535 || minPort > maxPort) {
            throw std::runtime_error("invalid range of ports");
        }
    } else if (name == "hide_ips") {
        hideIps = equalsIgnoreCase(next("true or false"), "true");
    } else if (name == "allow_connections") {
        allowConnections = Permission(words(in));
    } else if (name == "allow_connections_deny_reason") {
        denyReason = rest;
    } else if (name == "exempt") {
        exempt = Permission(words(in));
    } else if (name == "bouncer_ips") {
        bouncers.clear();
        for (const std::string &host : words(in)) {
            bouncers.push_back(Address::resolve(host));
        }
    } else if (name == "hideinstats") {
        // for the statistics commands, which are not in this version yet
    } else if (VFS_DIRECTIVES.count(name) || VFS_DIRECTIVES.count(plain)) {
        std::string path = next("the path"), reason;
        Pattern pattern = VFS_DIRECTIVES.count(name) ? Pattern::glob(path) : Pattern(path, true);
        Permission permission = readAcl(words(in), reason);
        _rules[name].push_back({pattern, permission, reason});
    } else if (PATH_DIRECTIVES.count(name)) {
        Pattern pattern = Pattern::glob(next("the path"));
        _rules[name].push_back({pattern, Permission(words(in)), ""});
    } else if (USER_DIRECTIVES.count(name)) {
        _users.emplace(name, Permission(words(in))); // the first line of a kind counts
    } else if (name == "creditcheck" || name == "creditloss") {
        Rule rule{Pattern::glob(next("the path")), {}, ""};
        rule.ratio = real(next("the ratio"));
        rule.permission = Permission(words(in));
        _rules[name].push_back(rule);
    } else if (name == "creditlimit") {
        Rule rule{Pattern::glob(next("the path")), {}, ""};
        std::string direction = lower(next("up or dn")), period = lower(next("the period"));
        static const std::map<std::string, TransferCounts::Period> periods = {{"all", TransferCounts::All},
                {"month", TransferCounts::Month}, {"week", TransferCounts::Week}, {"day", TransferCounts::Day}};
        if ((direction != "up" && direction != "dn") || !periods.count(period)) {
            throw std::runtime_error("expected up or dn, then all, month, week or day");
        }
        rule.upload = direction == "up";
        rule.period = periods.at(period);
        rule.bytes = parseBytes(next("the size"));
        rule.permission = Permission(words(in));
        _rules[name].push_back(rule);
    } else if (name == "msgpath") {
        std::string path = next("the path"), file = next("the file");
        const char *base = getenv("DRFTPD_CONFIG_PATH");
        try {
            std::string text = readFile((base ? std::string(base) + "/" : "") + "config/themes/text/" + file);
            _messages.push_back({path.size() > 1 && path.back() == '/' ? path.substr(0, path.size() - 1) : path, text,
                    Permission(words(in))});
        } catch (const std::runtime_error &e) {
            logError(std::string("msgpath in perms.conf: ") + e.what());
        }
    } else {
        logError("perms.conf: '" + name + "' is not known in this version, its line has no effect");
    }
}

std::shared_ptr<const Permissions> Permissions::parse(const std::string &text, const std::string &fileName) {
    auto permissions = std::make_shared<Permissions>();
    permissions->loginPrompt = std::string("DrFTPD ") + DRFTPD_VERSION + " https://github.com/drftpd-ng/drftpd";
    std::string firstError;
    int errors = 0, number = 0;
    for (const std::string &line : split(text, '\n')) {
        number++;
        if (trim(line).empty() || line[0] == '#') {
            continue;
        }
        try {
            permissions->readLine(line);
        } catch (const std::exception &e) {
            std::string error = fileName + " line " + std::to_string(number) + " '" + trim(line) + "': " + e.what();
            logError("Invalid permissions: " + error);
            firstError = errors++ ? firstError : error;
        }
    }
    if (errors) {
        throw std::runtime_error("Invalid permissions (" + std::to_string(errors) + " error(s)): " + firstError);
    }
    return permissions;
}

std::shared_ptr<const Permissions> Permissions::load() {
    const char *base = getenv("DRFTPD_CONFIG_PATH");
    std::string path = (base ? std::string(base) + "/" : "") + "config/perms.conf";
    if (access(path.c_str(), F_OK) != 0) {
        path += ".dist";
    }
    return parse(readFile(path), nameOf(path));
}

// ---- asking ----

static std::string withSlash(const std::string &directory) {
    return directory.back() == '/' ? directory : directory + "/";
}

const Permissions::Rule *Permissions::findRule(const std::string &directive, const std::string &path) const {
    auto rules = _rules.find(directive);
    if (rules != _rules.end()) {
        for (const Rule &rule : rules->second) {
            if (rule.pattern.matches(path)) {
                return &rule;
            }
        }
    }
    return nullptr;
}

const Permissions::Rule *Permissions::ruleFor(const std::string &type, const std::string &path,
                                              bool isDirectory) const {
    auto rules = _rules.find(type + "ex");
    if (rules != _rules.end()) {
        for (const Rule &rule : rules->second) {
            if (rule.pattern.find(path)) {
                return &rule;
            }
        }
    }
    return findRule(type, isDirectory ? withSlash(path) : path);
}

Decision Permissions::check(const std::string &type, const User &user, const Accounts &accounts,
                            const std::string &path, bool isDirectory) const {
    try {
        const Rule *rule = ruleFor(type, path, isDirectory);
        if (!rule) {
            return {type == "wipe", ""};
        }
        bool allowed = rule->permission.allows(&user, accounts);
        return {allowed, allowed ? "" : rule->reason};
    } catch (const PatternError &e) {
        logError("perms.conf: " + type + " is denied for " + path + ": " + e.what());
        return {false, ""};
    }
}

bool Permissions::isHiddenItself(const User *user, const Accounts &accounts, const std::string &path,
                                 bool isDirectory) const {
    try {
        const Rule *rule = ruleFor("privpath", path, isDirectory);
        return rule && !rule->permission.allows(user, accounts);
    } catch (const PatternError &e) {
        logError("perms.conf: " + path + " is hidden: " + e.what());
        return true;
    }
}

bool Permissions::isHidden(const User *user, const Accounts &accounts, const std::string &path,
                           bool isDirectory) const {
    if (!_rules.count("privpath") && !_rules.count("privpathex")) {
        return false;
    }
    if (isHiddenItself(user, accounts, path, isDirectory)) {
        return true;
    }
    for (std::string directory = path; directory != "/";) {
        directory = parentOf(directory);
        if (isHiddenItself(user, accounts, directory, true)) {
            return true;
        }
    }
    return false;
}

bool Permissions::checkPath(const std::string &directive, const User *user, const Accounts &accounts,
                            const std::string &directory) const {
    const Rule *rule = findRule(directive, withSlash(directory));
    return rule && rule->permission.allows(user, accounts);
}

bool Permissions::checkUser(const std::string &directive, const User *user, const Accounts &accounts) const {
    auto it = _users.find(directive);
    return it != _users.end() && it->second.allows(user, accounts);
}

double Permissions::creditLoss(const User &user, const Accounts &accounts, const std::string &directory) const {
    if (user.ratio() == 0) {
        return 0;
    }
    auto rules = _rules.find("creditloss");
    for (const Rule &rule : rules == _rules.end() ? std::vector<Rule>() : rules->second) {
        if (rule.pattern.matches(withSlash(directory)) && rule.permission.allows(&user, accounts)) {
            return rule.ratio;
        }
    }
    return 1;
}

double Permissions::creditGain(const User &user, const Accounts &accounts, const std::string &directory) const {
    auto rules = _rules.find("creditcheck");
    for (const Rule &rule : rules == _rules.end() ? std::vector<Rule>() : rules->second) {
        if (rule.pattern.matches(withSlash(directory)) && rule.permission.allows(&user, accounts)) {
            return rule.ratio;
        }
    }
    return user.ratio();
}

std::optional<std::string> Permissions::usedUpLimit(const User &user, const Accounts &accounts,
                                                    const std::string &directory, bool upload) const {
    static const char *names[] = {"ALL", "MONTH", "WEEK", "DAY"};
    auto rules = _rules.find("creditlimit");
    for (const Rule &rule : rules == _rules.end() ? std::vector<Rule>() : rules->second) {
        if (rule.upload == upload && (upload ? user.uploaded : user.downloaded).bytes[rule.period] > rule.bytes
                && rule.pattern.matches(withSlash(directory)) && rule.permission.allows(&user, accounts)) {
            return std::to_string(rule.bytes) + " bytes (" + names[rule.period] + ")";
        }
    }
    return std::nullopt;
}

std::vector<std::string> Permissions::messages(const User &user, const Accounts &accounts,
                                               const std::string &directory) const {
    std::vector<std::string> texts;
    for (const Message &message : _messages) {
        if (directory.rfind(message.path, 0) == 0 && message.permission.allows(&user, accounts)) {
            texts.push_back(message.text);
        }
    }
    return texts;
}

} // namespace drftpd
