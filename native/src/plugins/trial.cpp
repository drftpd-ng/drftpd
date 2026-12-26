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

#include "trial.h"

#include <algorithm>
#include <ctime>
#include <iterator>
#include <sstream>

namespace drftpd {

namespace {

const char *periodText(TransferCounts::Period period) {
    return period == TransferCounts::Month ? "MONTHUP" : period == TransferCounts::Week ? "WKUP" : "DAYUP";
}

std::string twoDigits(size_t number) {
    return (number < 10 ? "0" : "") + std::to_string(number);
}

/** How many entries the user wants to see. */
size_t wantedCount(const Call &call, int fallback) {
    try {
        int64_t count = parseLong(trim(call.argument));
        if (count >= 1 && count <= 100) {
            return size_t(count);
        }
    } catch (const std::invalid_argument &) {
    }
    return size_t(std::max(fallback, 0));
}

} // namespace

// ---- the configuration ----

void Trial::load(Host &) {
    reload();
    _master.whenPeriodEnds([this](TransferCounts::Period period) {
        for (const Rule &rule : rules()) {
            if (rule.period == period) {
                end(rule);
            }
        }
    });
    auto add = [&](const std::string &name, auto handler) {
        _master.commands.add("TrialManagerCommands." + name, [this, handler](Call &call) {
            return show([&](const Rule &rule, Reply &reply) { handler(call, rule, reply); });
        });
    };
    add("doTOP", [this](Call &call, const Rule &rule, Reply &reply) {
        rule.forGroups ? showGroups(call, rule, true, reply) : showUsers(call, rule, true, reply);
    });
    add("doCUT", [this](Call &call, const Rule &rule, Reply &reply) {
        rule.forGroups ? showGroups(call, rule, false, reply) : showUsers(call, rule, false, reply);
    });
    add("doPASSED", [this](Call &call, const Rule &rule, Reply &reply) {
        rule.forGroups ? showGroup(call, rule, reply) : showUser(call, rule, reply);
    });
    _master.commands.add("TrialManagerCommands.doTEST", [this](Call &) { // ends the month now
        for (const Rule &rule : rules()) {
            if (rule.period == TransferCounts::Month) {
                end(rule);
            }
        }
        return replies::ok();
    });
}

void Trial::reload() {
    Properties config = Properties::loadConfig("plugins/trial.conf");
    std::vector<Rule> rules;
    for (int i = 1; config.find(std::to_string(i) + ".type"); i++) {
        try {
            rules.push_back(ruleFrom(config, std::to_string(i) + "."));
        } catch (const std::exception &e) {
            logError("trial.conf: number " + std::to_string(i) + " is skipped: " + e.what());
        }
    }
    std::lock_guard lock(_mutex);
    _rules = std::move(rules);
}

Trial::Rule Trial::ruleFrom(const Properties &config, const std::string &number) {
    auto text = [&](const char *key, const char *fallback) { return trim(config.get(number + key, fallback)); };
    auto words = [&](const char *key) {
        std::istringstream in(text(key, ""));
        return std::vector<std::string>{std::istream_iterator<std::string>(in), {}};
    };
    auto numberOr = [&](const char *key, int fallback) {
        try {
            return int(parseLong(text(key, "")));
        } catch (const std::invalid_argument &) {
            return fallback;
        }
    };
    std::string type = text("type", "");
    if (!equalsIgnoreCase(type, "toptrial") && !equalsIgnoreCase(type, "grouptop")) {
        throw std::runtime_error("there is no type " + type);
    }
    std::string name = text("name", "");
    if (name.empty()) {
        throw std::runtime_error("it has no name");
    }
    int64_t period = parseLong(text("period", "0"));
    if (period < 1 || period > 3) {
        throw std::runtime_error("the period must be 1, 2 or 3");
    }
    return {equalsIgnoreCase(type, "grouptop"), name,
            period == 1 ? TransferCounts::Month : period == 2 ? TransferCounts::Week : TransferCounts::Day,
            words("pass"), words("fail"), Permission(text("perms", "")), numberOr("list", 10), numberOr("keep", 10),
            int(parseLong(text("percent", "0"))), parseLong(text("min", "-1")) * 1000 * 1000 * 1000};
}

std::vector<Trial::Rule> Trial::rules() const {
    std::lock_guard lock(_mutex);
    return _rules;
}

// ---- who takes part ----

std::vector<User> Trial::usersOf(const Rule &rule) const {
    std::vector<User> users = _master.accounts.users();
    std::erase_if(users, [&](const User &user) {
        return user.isDeleted() || !rule.users.allows(&user, _master.accounts);
    });
    std::stable_sort(users.begin(), users.end(), [&](const User &a, const User &b) {
        return a.uploaded.bytes[rule.period] > b.uploaded.bytes[rule.period];
    });
    return users;
}

std::vector<Trial::GroupTotal> Trial::groupsOf(const Rule &rule, const std::vector<User> &users) {
    std::vector<GroupTotal> groups;
    for (const User &user : users) {
        auto group = std::find_if(groups.begin(), groups.end(),
                                  [&](const GroupTotal &total) { return total.name == user.group; });
        if (group == groups.end()) {
            group = groups.insert(groups.end(), {user.group});
        }
        group->bytes += user.uploaded.bytes[rule.period];
        group->members++;
    }
    std::stable_sort(groups.begin(), groups.end(),
                     [](const GroupTotal &a, const GroupTotal &b) { return a.average() > b.average(); });
    return groups;
}

int64_t Trial::share(const Rule &rule, const std::vector<User> &users) {
    return users.empty() ? 0 : users[0].uploaded.bytes[rule.period] / 100 * rule.percent;
}

std::string Trial::timeLeft(const Rule &rule) const {
    time_t now = time(nullptr);
    tm end{};
    localtime_r(&now, &end);
    end.tm_hour = end.tm_min = end.tm_sec = 0;
    end.tm_isdst = -1;
    if (rule.period == TransferCounts::Month) {
        end.tm_mday = 1;
        end.tm_mon++;
    } else if (rule.period == TransferCounts::Week) {
        end.tm_mday += 7 - (end.tm_wday + (_master.weekStartsOnMonday() ? 6 : 0)) % 7;
    } else {
        end.tm_mday++;
    }
    int64_t seconds = mktime(&end) - now;
    const std::pair<int64_t, const char *> units[] = {{86400, " Days"}, {3600, " Hours"}, {60, " Minutes"}};
    for (auto [length, name] : units) {
        if (seconds >= length) {
            return std::to_string(seconds / length) + name;
        }
    }
    return std::to_string(seconds) + " Seconds";
}

// ---- the end of the period ----

void Trial::end(const Rule &rule) {
    std::vector<User> users = usersOf(rule);
    int64_t atLeast = share(rule, users);
    int passed = 0, number = 0;
    const std::string start = rule.forGroups ? "grouptop." : "toptrial.";
    const Values about{{"name", rule.name}, {"min", std::to_string(rule.min)}, {"period", periodText(rule.period)}};
    std::vector<std::pair<std::string, Values>> lines{{start + "header", about}};
    for (const User &user : users) {
        int64_t uploaded = user.uploaded.bytes[rule.period];
        bool passes = uploaded > rule.min && uploaded >= atLeast && passed < rule.keep;
        passed += passes;
        lines.emplace_back(start + (passes ? "passed" : "failed"), Values{{"num", std::to_string(++number)},
                {"name", user.name}, {"bytes", formatBytes(uploaded)},
                {"files", std::to_string(user.uploaded.files[rule.period])}});
        logInfo("Trial " + rule.name + ": " + user.name + (passes ? " passed with " : " failed with ")
                + formatBytes(uploaded));
        try {
            treat(user, passes ? rule.pass : rule.fail);
        } catch (const std::exception &e) {
            logError("Trial " + rule.name + " failed with " + user.name + ": " + e.what());
        }
    }
    if (users.empty()) {
        lines.emplace_back(start + "empty", about);
    }
    _master.announce(rule.forGroups ? "trialmanager.grouptop" : "trialmanager.toptrial", "", [lines](Announcer &to) {
        for (const auto &[key, values] : lines) {
            to.say(key, values);
        }
    });
}

void Trial::treat(const User &user, const std::vector<std::string> &command) {
    if (command.empty()) {
        return;
    }
    Accounts &accounts = _master.accounts;
    bool changes = equalsIgnoreCase(command[0], "chgrp"), sets = equalsIgnoreCase(command[0], "setgrp");
    if (changes || sets) {
        for (size_t i = 1; i < (sets ? std::min<size_t>(command.size(), 2) : command.size()); i++) {
            std::optional<Group> group = accounts.group(command[i]);
            if (!group) {
                logError("trial.conf names a group that does not exist: " + command[i]);
                continue;
            }
            accounts.update(user.name, [&](User &u) {
                if (sets) {
                    u.group = group->name;
                } else if (std::erase(u.groups, group->name) == 0 && u.group != group->name) {
                    u.groups.push_back(group->name);
                }
            });
        }
    } else if (command.size() == 1 && equalsIgnoreCase(command[0], "delete")) {
        accounts.setDeleted(user.name, true);
    } else if (command.size() == 1 && equalsIgnoreCase(command[0], "purge")) {
        accounts.setDeleted(user.name, true);
        accounts.removeUser(user.name);
    }
}

// ---- the commands ----

Reply Trial::show(const std::function<void(const Rule &, Reply &)> &add) const {
    Reply reply = replies::ok();
    std::vector<Rule> rules = this->rules();
    for (const Rule &rule : rules) {
        add(rule, reply);
    }
    if (rules.empty()) {
        reply.add("No Trial Types Loaded With This Command");
    }
    return reply;
}

void Trial::showUsers(Call &call, const Rule &rule, bool all, Reply &reply) const {
    std::vector<User> users = usersOf(rule);
    const int64_t atLeast = share(rule, users), quota = std::max(rule.min, atLeast);
    const std::string list = all ? "toptrial.top." : "toptrial.cut.";
    auto text = [&](const std::string &key, const Values &values) { reply.add(call.session.text(key, values)); };
    text(list + (rule.min > 0 ? "header.min" : "header"), {{"name", rule.name}, {"min", formatBytes(rule.min)},
            {"period", periodText(rule.period)}, {"time", timeLeft(rule)}, {"keep", std::to_string(rule.keep)},
            {"percent", std::to_string(rule.percent)}, {"racers", std::to_string(users.size())}});
    auto percent = [&](int64_t part) { return quota > 0 ? std::to_string(part * 100 / quota) + "%" : "-"; };
    for (size_t i = 1; i <= std::min(users.size(), wantedCount(call, rule.list)); i++) {
        const User &user = users[i - 1];
        int64_t uploaded = user.uploaded.bytes[rule.period], missing = quota - uploaded;
        Values values{{"upbytes", formatBytes(uploaded)}, {"usernick", user.name}, {"usergroup", user.group},
                      {"rank", twoDigits(i)}};
        if (int64_t(i) <= rule.keep && missing <= 0) {
            if (all) {
                values["above"] = formatBytes(-missing);
                values["perc_above"] = quota > 0 ? std::to_string(-missing * 100 / quota + 100) + "%" : "-";
                text("toptrial.top.passed", values);
            }
        } else {
            values["missing"] = formatBytes(missing);
            values["perc_missing"] = percent(missing);
            values["perc_complete"] = quota > 0 ? std::to_string(100 - missing * 100 / quota) + "%" : "-";
            text(list + "failed", values);
        }
    }
}

void Trial::showGroups(Call &call, const Rule &rule, bool all, Reply &reply) const {
    std::vector<User> users = usersOf(rule);
    std::vector<GroupTotal> groups = groupsOf(rule, users);
    const std::string list = all ? "grouptop.top." : "grouptop.cut.", count = std::to_string(groups.size());
    auto text = [&](const std::string &key, const Values &values) { reply.add(call.session.text(key, values)); };
    text(list + (rule.min > 0 ? "header.min" : "header"), {{"name", rule.name}, {"min", formatBytes(rule.min)},
            {"period", periodText(rule.period)}, {"time", timeLeft(rule)}, {"keep", std::to_string(rule.keep)},
            {"percent", std::to_string(rule.percent)}, {"grps", count}, {"groups", count}});
    for (size_t i = 1; i <= std::min(groups.size(), wantedCount(call, rule.list)); i++) {
        const GroupTotal &group = groups[i - 1];
        int64_t min = rule.min * group.members;
        bool passes = int64_t(i) <= rule.keep && group.bytes >= min && group.bytes >= share(rule, users);
        if (passes && !all) {
            continue;
        }
        text(list + (passes ? "passed" : "failed"), {{"min", formatBytes(min)}, {"grpbytes", formatBytes(group.bytes)},
                {"avgbytes", formatBytes(group.average())}, {"grpname", group.name},
                {"grpsize", std::to_string(group.members)}, {"grprank", std::to_string(i)}, {"rank", twoDigits(i)}});
    }
}

void Trial::showUser(Call &call, const Rule &rule, Reply &reply) const {
    std::string name = call.argument.empty() ? call.user : call.argument;
    std::vector<User> users = usersOf(rule);
    auto user = std::find_if(users.begin(), users.end(), [&](const User &u) { return u.name == name; });
    if (user == users.end()) {
        reply.add(call.session.text("toptrial.place.notfound", {{"name", name}}));
        return;
    }
    const int64_t rank = user - users.begin() + 1, uploaded = user->uploaded.bytes[rule.period];
    const std::string time = timeLeft(rule);
    Values lead{{"time", time}};
    if (rank > 1) {
        lead["userlead"] = std::prev(user)->name;
        lead["diff"] = formatBytes(std::prev(user)->uploaded.bytes[rule.period] - uploaded);
    }
    std::string place = call.session.text(rank == 1 ? "toptrial.place.winning" : "toptrial.place.losing", lead);
    reply.add(call.session.text(rank <= rule.keep && uploaded >= std::max(rule.min, share(rule, users))
                                        ? "toptrial.place.passed" : "toptrial.place.failed",
            {{"name", rule.name}, {"usernick", user->name}, {"usergroup", user->group}, {"rank", std::to_string(rank)},
             {"up", formatBytes(uploaded)}, {"time", time}, {"place", place}}));
}

void Trial::showGroup(Call &call, const Rule &rule, Reply &reply) const {
    std::string name = call.argument.empty() ? call.account().group : call.argument;
    if (!_master.accounts.group(name)) {
        return;
    }
    std::vector<User> users = usersOf(rule);
    std::vector<GroupTotal> groups = groupsOf(rule, users);
    auto group = std::find_if(groups.begin(), groups.end(), [&](const GroupTotal &g) { return g.name == name; });
    if (group == groups.end()) {
        reply.add(call.session.text("grouptop.passed.nosuchgroup", {{"grpname", name}}));
        return;
    }
    const int64_t rank = group - groups.begin() + 1, min = rule.min * group->members;
    bool passes = rank <= rule.keep && group->bytes >= min && group->bytes >= share(rule, users);
    reply.add(call.session.text(passes ? "grouptop.passed.passed.header" : "grouptop.passed.failed.header",
            {{"grpname", name}, {"min", formatBytes(min)}, {"upBytes", formatBytes(group->bytes)},
             {"size", std::to_string(group->members)}, {"upBytesPU", formatBytes(group->average())},
             {"rank", std::to_string(rank)}, {"percent", std::to_string(rule.percent)}}));
    int count = 0;
    for (const User &user : users) {
        if (!user.isMemberOf(name)) {
            continue;
        }
        count++;
        int64_t uploaded = user.uploaded.bytes[rule.period];
        reply.add(call.session.text(count <= rule.keep && uploaded >= rule.min ? "grouptop.passed.passed"
                                                                              : "grouptop.passed.failed",
                {{"name", rule.name}, {"usernick", user.name}, {"usergroup", user.group},
                 {"rank", std::to_string(count)}, {"up", formatBytes(uploaded)}, {"time", timeLeft(rule)}}));
    }
}

} // namespace drftpd
