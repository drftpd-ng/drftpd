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

#include "traffic.h"

#include <algorithm>

namespace drftpd {

/** The speed of a transfer says little before. */
static constexpr int64_t MIN_ELAPSED = 3000;

// ---- the configuration ----

void Traffic::load(Host &host) {
    reload();
    Commands &commands = _master.commands;
    for (bool isUpload : {true, false}) {
        const char *command = isUpload ? "STOR" : "RETR";
        commands.before(command, 100, [this, isUpload](Call &call) -> std::optional<Reply> {
            setSpeeds(call, isUpload);
            return std::nullopt;
        });
        commands.after(command, 5, [this, isUpload](Call &call, Reply &reply) { afterTransfer(call, reply, isUpload); });
    }
    host.every(std::chrono::seconds(5), [this] { findDuals(); });
}

void Traffic::reload() {
    Properties config = Properties::loadConfig("plugins/traffic.conf");
    std::vector<Rule> rules;
    for (int i = 1; config.find(std::to_string(i) + ".type"); i++) {
        try {
            rules.push_back(ruleFrom(config, std::to_string(i) + "."));
        } catch (const std::exception &e) {
            logError("traffic.conf: number " + std::to_string(i) + " is skipped: " + e.what());
        }
    }
    std::lock_guard lock(_mutex);
    _rules = std::move(rules);
    _lastActions.clear();
}

Traffic::Rule Traffic::ruleFrom(const Properties &config, const std::string &number) {
    auto text = [&](const char *key, const char *fallback) { return trim(config.get(number + key, fallback)); };
    auto integer = [&](const char *key, const char *fallback) {
        int64_t value = 0;
        try {
            value = parseLong(text(key, fallback));
        } catch (const std::invalid_argument &) {
            value = -1;
        }
        if (value < 0 || value > INT32_MAX) {
            throw std::runtime_error(std::string(key) + " is not valid");
        }
        return value;
    };
    std::string type = text("type", "");
    bool isDual = equalsIgnoreCase(type, "dual");
    if (isDual) {
        type = text("action", "default");
    }
    const std::map<std::string, Rule::Action, IgnoreCaseLess> actions{
            {"default", Rule::None}, {"kick", Rule::Kick}, {"ban", Rule::Ban}};
    auto action = actions.find(type);
    if (action == actions.end()) {
        throw std::runtime_error("there is no " + std::string(isDual ? "action " : "type ") + type);
    }
    std::string included = text("include", ""), excluded = text("exclude", "");
    if (excluded == "*" || excluded == ".*") {
        throw std::runtime_error("it excludes every path");
    }
    Rule rule{action->second, text("name", ""),
              text("reason", action->second == Rule::Ban ? "Transferring Too Slow" : "Slow Kick"),
              integer("minspeed", "0") * 1000, integer("maxspeed", "0") * 1000,
              Pattern(included == "*" ? ".*" : included), Pattern(excluded), Permission(text("perms", "")),
              equalsIgnoreCase(text("up", "false"), "true"), equalsIgnoreCase(text("dn", "false"), "true"),
              0, integer("bantime", "300") * 1000, equalsIgnoreCase(text("kickall", "true"), "true"), isDual, 0, 0, 0};
    if (rule.name.empty()) {
        throw std::runtime_error("it has no name");
    }
    if (std::string percent = text("activateat", ""); !percent.empty()) {
        try {
            rule.activateAt = int(integer("activateat", ""));
        } catch (const std::runtime_error &) {
        }
        if (rule.activateAt < 1 || rule.activateAt > 100) {
            logWarn("traffic.conf: " + rule.name + " always acts, activateat must be from 1 to 100");
            rule.activateAt = 0;
        }
    }
    if (isDual) {
        rule.limit = size_t(integer("limit", "2"));
        rule.cooldown = integer("cooldown", "60") * 1000;
        rule.takenCredits = integer("takecredits", "0") * 1024;
        if (rule.minSpeed == 0 || rule.limit < 2 || (!rule.uploads && !rule.downloads) || rule.users.empty()) {
            throw std::runtime_error("type Dual needs minspeed, up or dn, perms, and a limit of 2 or more");
        }
    }
    return rule;
}

bool Traffic::Rule::isFor(const std::string &directory, const User &user, const Accounts &accounts) const {
    return included.matches(directory) && !excluded.matches(directory) && users.allows(&user, accounts);
}

std::vector<Traffic::Rule> Traffic::rules() const {
    std::lock_guard lock(_mutex);
    return _rules;
}

// ---- slow transfers ----

void Traffic::setSpeeds(Call &call, bool isUpload) const {
    std::vector<Rule> rules = this->rules();
    std::optional<User> user = _master.accounts.user(call.user);
    if (!user || call.argument.empty()) {
        return;
    }
    std::string directory = parentOf(resolvePath(call.session.directory(), call.argument));
    for (const Rule &rule : rules) {
        if (!rule.isDual && (isUpload ? rule.uploads : rule.downloads)
                && rule.isFor(directory, *user, _master.accounts)) {
            call.minSpeed = rule.minSpeed;
            call.maxSpeed = rule.maxSpeed;
            return;
        }
    }
}

void Traffic::afterTransfer(Call &call, Reply &reply, bool isUpload) {
    if (!call.transfer || !call.transfer->tooSlow) {
        return;
    }
    const FinishedTransfer &transfer = *call.transfer;
    std::vector<Rule> rules = this->rules();
    User user = call.account();
    for (const Rule &rule : rules) {
        if (rule.isDual || !(isUpload ? rule.uploads : rule.downloads)
                || !rule.isFor(parentOf(transfer.path), user, _master.accounts)) {
            continue;
        }
        if (isActive(rule, transfer.path)) {
            int64_t speed = transfer.millis > 0 ? transfer.bytes * 1000 / transfer.millis : 0;
            act(rule, {call.user, transfer.path, transfer.slave, isUpload, speed, transfer.bytes}, call.session);
            if (rule.action != Rule::None) {
                reply = Reply(426, rule.reason);
            }
        }
        return;
    }
}

bool Traffic::isActive(const Rule &rule, const std::string &path) {
    if (rule.activateAt == 0) {
        return true;
    }
    try {
        std::optional<Sfv> sfv = _releases.sfv(parentOf(path));
        if (!sfv || sfv->entries.empty()) {
            return true;
        }
        int64_t present = 0;
        for (const Entry &file : _releases.files(*sfv, parentOf(path))) {
            present += file.size > 0 && !file.uploading && !equalsIgnoreCase(file.name, nameOf(path));
        }
        return present * 100 >= int64_t(rule.activateAt) * sfv->total();
    } catch (const std::exception &e) {
        logDebug("Traffic can not read the .sfv of " + path + ": " + e.what());
        return true;
    }
}

void Traffic::act(const Rule &rule, const Slow &transfer, Session &session) const {
    logInfo("Traffic " + rule.name + ": " + transfer.user + (transfer.isUpload ? " uploads " : " downloads ")
            + transfer.path + " with " + formatBytes(transfer.speed) + "/s, " + formatBytes(transfer.transferred)
            + " with " + transfer.slave + (rule.action == Rule::Ban ? ": banned" : rule.action == Rule::Kick
            ? ": kicked" : ""));
    std::string action = rule.action == Rule::Ban ? "ban" : rule.action == Rule::Kick ? "kick" : "default";
    std::string key = std::string("traffic.") + (rule.isDual ? "dual" : action) + (transfer.isUpload ? ".up" : ".dn");
    Values values{{"action", action}, {"nickname", transfer.user},
            {"file", nameOf(transfer.path)}, {"path", parentOf(transfer.path)}, {"slave", transfer.slave},
            {"transfered", formatBytes(transfer.transferred)}, {"minspeed", formatBytes(rule.minSpeed) + "/s"},
            {"speed", formatBytes(transfer.speed) + "/s"}, {"bantime", formatDuration(rule.banMillis)}};
    _master.announce(std::string("trafficmanager.") + (rule.isDual ? "dual" : action == "default" ? "def" : action), "",
                     [key, values](Announcer &to) { to.say(key, values); });
    if (rule.action == Rule::None) {
        return;
    }
    if (rule.action == Rule::Ban) {
        _master.accounts.update(transfer.user, [&](User &user) {
            user.setDate("ban_time", nowMillis() + rule.banMillis);
            user.setText("banreason", rule.reason);
        });
        if (rule.kicksAll) {
            for (const auto &other : _master.sessions()) {
                if (other->user() == transfer.user) {
                    other->stop(rule.reason);
                }
            }
        }
    }
    session.stop(rule.reason);
    if (rule.action == Rule::Ban && transfer.isUpload) {
        try {
            if (std::optional<Entry> file = _master.vfs.find(transfer.path); file && file->isFile()) {
                _master.files.remove(*file);
            }
        } catch (const VfsError &) { // somebody else was faster
        }
    }
}

// ---- several transfers of one release ----

void Traffic::findDuals() {
    std::vector<Rule> rules = this->rules();
    std::erase_if(rules, [](const Rule &rule) { return !rule.isDual; });
    if (rules.empty()) {
        return;
    }
    struct Running {
        std::shared_ptr<Session> session;
        Session::Info info;
    };
    std::map<std::string, std::vector<Running>> groups; // by user, directory and direction
    for (const auto &session : _master.sessions()) {
        Session::Info info = session->info();
        if (!info.user.empty() && info.direction != Direction::Unknown && info.elapsed >= MIN_ELAPSED) {
            groups[(info.direction == Direction::Upload ? "U" : "D") + info.user + '\0' + parentOf(info.file)]
                    .push_back({session, info});
        }
    }
    const int64_t now = nowMillis();
    for (auto &[key, all] : groups) {
        const Session::Info &first = all[0].info;
        std::optional<User> user = _master.accounts.user(first.user);
        for (size_t i = 0; user && i < rules.size(); i++) {
            const Rule &rule = rules[i];
            bool isUpload = first.direction == Direction::Upload;
            if (!(isUpload ? rule.uploads : rule.downloads)
                    || !rule.isFor(parentOf(first.file), *user, _master.accounts)) {
                continue;
            }
            std::vector<Running> fast;
            std::copy_if(all.begin(), all.end(), std::back_inserter(fast),
                         [&](const Running &running) { return running.info.speed >= rule.minSpeed; });
            if (fast.size() < rule.limit) {
                continue;
            }
            {
                std::lock_guard lock(_mutex);
                std::erase_if(_lastActions, [&](const auto &last) { return now >= last.second; });
                if (!_lastActions.try_emplace(std::to_string(i) + key, now + rule.cooldown).second) {
                    break;
                }
            }
            if (rule.takenCredits > 0) {
                _master.accounts.update(user->name, [&](User &u) { u.credits -= rule.takenCredits; });
            }
            const Running &newest = *std::min_element(fast.begin(), fast.end(), [](const Running &a, const Running &b) {
                return a.info.elapsed < b.info.elapsed;
            });
            act(rule, {user->name, newest.info.file, newest.info.slave, isUpload, newest.info.speed,
                       newest.info.transferred}, *newest.session);
            break; // one rule is enough
        }
    }
}

} // namespace drftpd
