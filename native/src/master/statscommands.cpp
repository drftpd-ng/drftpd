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
#include "master.h"

#include <algorithm>

/** SITE ALUP and the like, STATS, TRAFFIC and NEW. */
namespace drftpd {

namespace {

const TransferCounts &countsOf(const User &user, bool isUpload) {
    return isUpload ? user.uploaded : user.downloaded;
}

std::string rateText(int64_t bytes, int64_t millis) {
    return millis <= 0 ? "- k/s" : formatBytes(int64_t(double(bytes) / (double(millis) / 1000.0))) + "/s";
}

/** A text file of the themes, when there is one. */
void addFile(Reply &reply, const std::string &name) {
    try {
        reply.add(loadText(name));
    } catch (const std::runtime_error &) {
    }
}

/** The text of the theme, or else the file. */
void addTextOrFile(Call &call, Reply &reply, const std::string &key, const std::string &file) {
    std::string text = call.session.text(key);
    if (text == key) {
        addFile(reply, file);
    } else {
        reply.add(text);
    }
}

struct Ranking {
    std::string name; // "alup"
    bool isUpload;
    TransferCounts::Period period;
};

const std::pair<const char *, TransferCounts::Period> PERIODS[] = {{"al", TransferCounts::All},
        {"month", TransferCounts::Month}, {"wk", TransferCounts::Week}, {"day", TransferCounts::Day}};

/** [<how many>] [<whom, as in perms.conf>] */
Reply rankUsers(Call &call, const Ranking &ranking) {
    size_t count = 10;
    std::vector<std::string> words = call.words();
    if (!words.empty()) {
        try {
            count = size_t(std::max<int64_t>(0, parseLong(words[0])));
            words.erase(words.begin());
        } catch (const std::invalid_argument &) {
        }
    }
    const Accounts &accounts = call.master.accounts;
    std::vector<User> users = accounts.users();
    Permission hidden = call.master.permissions()->hiddenInStats, wanted(words);
    std::erase_if(users, [&](const User &user) {
        return hidden.allows(&user, accounts) || (!words.empty() && !wanted.allows(&user, accounts));
    });
    std::stable_sort(users.begin(), users.end(), [&](const User &a, const User &b) {
        return countsOf(a, ranking.isUpload).bytes[ranking.period] > countsOf(b, ranking.isUpload).bytes[ranking.period];
    });
    users.resize(std::min(users.size(), count));

    Reply reply = replies::ok();
    addTextOrFile(call, reply, ranking.name + ".header", ranking.name + "_header.txt");
    int place = 0;
    for (const User &user : users) {
        Values values = Session::values(user);
        values["pos"] = std::to_string(++place);
        for (bool isUpload : {true, false}) {
            const TransferCounts &counts = countsOf(user, isUpload);
            std::string start = isUpload ? "up" : "dn";
            for (auto [period, end] : {std::pair(TransferCounts::All, ""), std::pair(TransferCounts::Month, "month"),
                                       std::pair(TransferCounts::Week, "week"), std::pair(TransferCounts::Day, "day")}) {
                values[start + "bytes" + end] = formatBytes(counts.bytes[period]);
                values[start + "files" + end] = std::to_string(counts.files[period]);
                values[start + "rate" + end] = rateText(counts.bytes[period], counts.millis[period]);
            }
        }
        reply.add(call.master.theme()->format(ranking.name, values));
    }
    addTextOrFile(call, reply, ranking.name + ".footer", ranking.name + "_footer.txt");
    return reply;
}

struct Sum {
    std::string name;
    int64_t bytes = 0, files = 0, millis = 0, members = 0;

    void add(const TransferCounts &counts, TransferCounts::Period period) {
        bytes += counts.bytes[period];
        files += counts.files[period];
        millis += counts.millis[period];
        members++;
    }
    std::string average() const {
        return formatBytes(millis <= 0 ? 0 : int64_t(double(bytes) / (double(millis) / 1000.0)));
    }
};

Reply rankGroups(Call &call, const Ranking &ranking) {
    size_t count = 10;
    if (!call.argument.empty()) {
        try {
            count = size_t(std::max<int64_t>(0, parseLong(call.argument)));
        } catch (const std::invalid_argument &) {
        }
    }
    std::map<std::string, Sum> sums;
    for (const User &user : call.master.accounts.users()) {
        sums[user.group].add(countsOf(user, ranking.isUpload), ranking.period);
    }
    std::vector<Sum> groups;
    for (auto &[name, sum] : sums) {
        sum.name = name;
        groups.push_back(sum);
    }
    std::stable_sort(groups.begin(), groups.end(), [](const Sum &a, const Sum &b) { return a.bytes > b.bytes; });
    groups.resize(std::min(groups.size(), count));

    Reply reply = replies::ok();
    addFile(reply, "g" + ranking.name + "_header.txt");
    int place = 0;
    for (const Sum &group : groups) {
        reply.add(call.master.theme()->format("morestats.grpstats", {{"none", ""}, {"pos", std::to_string(++place)},
                {"grp", group.name}, {"files", std::to_string(group.files)}, {"megs", formatBytes(group.bytes)},
                {"average", group.average()}, {"members", std::to_string(group.members)}}));
    }
    addFile(reply, "g" + ranking.name + "_footer.txt");
    return reply;
}

Reply showTraffic(Call &call) {
    std::vector<User> users = call.master.accounts.users();
    Reply reply = replies::ok();
    addFile(reply, "traffic_header.txt");
    for (auto [period, name] : {std::pair(TransferCounts::All, "Total"), std::pair(TransferCounts::Month, "Month"),
                                std::pair(TransferCounts::Week, "Week"), std::pair(TransferCounts::Day, "Day")}) {
        for (bool isUpload : {true, false}) {
            Sum sum;
            for (const User &user : users) {
                sum.add(countsOf(user, isUpload), period);
            }
            reply.add(call.master.theme()->format("morestats.trafficstats",
                    {{"stat", std::string(name) + (isUpload ? " Uploads" : " Downloads")}, {"average", sum.average()},
                     {"megs", formatBytes(sum.bytes)}, {"files", std::to_string(sum.files)}}));
        }
    }
    addFile(reply, "traffic_footer.txt");
    return reply;
}

Reply showStats(Call &call) {
    if (call.argument.empty()) {
        return replies::syntaxError();
    }
    std::optional<User> user = call.master.accounts.user(call.argument);
    if (!user || user->isDeleted()) {
        return {200, "No such user: " + call.argument};
    }
    Values values{{"created", formatDate(user->number("created"))}};
    std::vector<User> all = call.master.accounts.users();
    for (auto [name, period] : PERIODS) {
        for (bool isUpload : {true, false}) {
            const TransferCounts &own = countsOf(*user, isUpload);
            auto place = 1 + std::count_if(all.begin(), all.end(), [&](const User &other) {
                return countsOf(other, isUpload).bytes[period] > own.bytes[period];
            });
            std::string start = (period == TransferCounts::Month ? "mn" : std::string(name)) + (isUpload ? "up" : "dn");
            values[start + "files"] = std::to_string(own.files[period]);
            values[start + "bytes"] = formatBytes(own.bytes[period]);
            values[start + "rank"] = std::to_string(place);
        }
    }
    return replies::ok().add(call.session.text("stats", values));
}

/** [<section>] [<how many>] */
Reply showNew(Call &call) {
    int64_t count = parseLong(call.setting("default", "5")), most = parseLong(call.setting("max", "25"));
    std::vector<std::string> words = call.words();
    if (words.size() > 2) {
        throw ImproperUsage();
    }
    std::optional<Section> only;
    for (const std::string &word : words) {
        try {
            count = std::min(parseLong(word), most);
            break;
        } catch (const std::invalid_argument &) {
        }
        if (only) {
            throw ImproperUsage();
        }
        only = call.master.sections()->named(word, call.master.vfs);
        if (!only) {
            return {501, "Invalid/Non-Existant section"};
        }
    }
    std::vector<Section> sections = only ? std::vector<Section>{*only} : call.master.sections()->all(call.master.vfs);
    if (!only) {
        std::vector<std::string> hidden = split(trim(call.setting("filtered_sections", "")), ' ');
        std::erase_if(sections, [&](const Section &s) {
            return std::find(hidden.begin(), hidden.end(), s.name) != hidden.end();
        });
    }
    User user = call.account();
    std::vector<Entry> directories;
    for (const Section &section : sections) {
        try {
            for (Entry &entry : call.master.files.list(user, section.current)) {
                if (entry.isDirectory()) {
                    directories.push_back(std::move(entry));
                }
            }
        } catch (const VfsError &) { // the directory of today is not there yet
        }
    }
    Reply reply = replies::ok();
    if (directories.empty()) {
        return reply.add(call.session.text("new.empty"));
    }
    std::stable_sort(directories.begin(), directories.end(),
                     [](const Entry &a, const Entry &b) { return a.created > b.created; });
    directories.resize(std::min(directories.size(), size_t(std::max<int64_t>(count, 0))));
    reply.add(call.session.text("header"));
    int place = 0;
    for (const Entry &directory : directories) {
        size_t files = 0;
        try {
            files = call.master.files.list(user, directory.path).size();
        } catch (const VfsError &) {
            continue;
        }
        std::optional<Section> section = call.master.sections()->of(directory.path);
        reply.add(call.session.text("new", {{"pos", std::to_string(++place)},
                {"name", only ? directory.path : directory.name}, {"section", section ? section->name : ""},
                {"sectioncolor", section ? section->color : "15"}, {"diruser", directory.user},
                {"files", std::to_string(files)}, {"size", formatBytes(directory.size)},
                {"age", formatDuration(nowMillis() - directory.lastModified)}}));
    }
    return reply.add(call.session.text("footer"));
}

} // namespace

void addStatsCommands(Commands &commands) {
    for (auto [name, period] : PERIODS) {
        for (bool isUpload : {true, false}) {
            Ranking ranking{std::string(name) + (isUpload ? "up" : "dn"), isUpload, period};
            std::string command = ranking.name;
            std::transform(command.begin(), command.end(), command.begin(), toupper);
            commands.add("TransferStatistics.doSITE_" + command, [ranking](Call &call) { return rankUsers(call, ranking); });
            commands.add("MoreStats.doSITE_G" + command, [ranking](Call &call) { return rankGroups(call, ranking); });
        }
    }
    commands.add("TransferStatistics.doSITE_STATS", showStats);
    commands.add("MoreStats.doSITE_TRAFFIC", showTraffic);
    commands.add("New.doNEW", showNew);
}

} // namespace drftpd
