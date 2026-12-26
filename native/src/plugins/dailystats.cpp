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
#include "dailystats.h"

#include <algorithm>

namespace drftpd {

void DailyStats::load(Host &) {
    reload();
    _master.whenPeriodEnds([this](TransferCounts::Period period) {
        announce(period, true);
        announce(period, false);
    });
}

void DailyStats::reload() {
    Properties config = Properties::loadConfig("plugins/dailystats.conf");
    int64_t count = 5;
    try {
        count = std::max<int64_t>(0, parseLong(trim(config.get("outputnum", "5"))));
    } catch (const std::invalid_argument &) {
        logWarn("dailystats.conf: outputnum is not a number, using 5");
    }
    std::vector<std::string> exempt = split(config.get("exempt", ""), ' ');
    std::erase(exempt, "");
    std::lock_guard lock(_mutex);
    _showsIdle = config.isTrue("showzero", false);
    _count = size_t(count);
    _exemptGroups = std::move(exempt);
}

void DailyStats::announce(TransferCounts::Period period, bool isUpload) {
    if (!_master.isAnnouncing()) {
        return;
    }
    std::unique_lock lock(_mutex);
    const bool showsIdle = _showsIdle;
    const size_t count = _count;
    const std::vector<std::string> exempt = _exemptGroups;
    lock.unlock();

    struct Total {
        std::string name;
        int64_t files, bytes;
    };
    std::vector<Total> totals;
    for (const User &user : _master.accounts.users()) {
        bool isExempt = user.isDeleted() || std::any_of(exempt.begin(), exempt.end(), [&](const std::string &name) {
            return user.isMemberOf(name) || equalsIgnoreCase(user.group, name) || equalsIgnoreCase(user.name, name);
        });
        if (!isExempt) {
            const TransferCounts &counts = isUpload ? user.uploaded : user.downloaded;
            totals.push_back({user.name, counts.files[period], counts.bytes[period]});
        }
    }
    std::stable_sort(totals.begin(), totals.end(), [](const Total &a, const Total &b) { return a.bytes > b.bytes; });

    const std::string key = std::string("dailystats.") + (period == TransferCounts::Month ? "month"
            : period == TransferCounts::Week ? "wk" : "day") + (isUpload ? "up" : "dn");
    std::vector<std::pair<std::string, Values>> lines{{key, {}}};
    int64_t files = 0, bytes = 0, topFiles = 0, topBytes = 0;
    for (size_t i = 0; i < totals.size(); i++) {
        const Total &total = totals[i];
        if (total.bytes > 0) {
            files += total.files;
            bytes += total.bytes;
        }
        if (i < count && (total.bytes > 0 || showsIdle)) {
            topFiles += total.files;
            topBytes += total.bytes;
            lines.emplace_back(key + ".item", Values{{"num", std::to_string(i + 1)}, {"name", total.name},
                    {"files", std::to_string(total.files)}, {"bytes", formatBytes(total.bytes)}});
        }
    }
    if (lines.size() == 1) {
        lines.emplace_back(key + ".none", Values{});
    } else {
        lines.emplace_back(key + ".toptotal", Values{{"topTotalFiles", std::to_string(topFiles)},
                {"topTotalBytes", formatBytes(topBytes)}});
        lines.emplace_back(key + ".total", Values{{"totalFiles", std::to_string(files)},
                {"totalBytes", formatBytes(bytes)}});
    }
    _master.announce(key, "", [lines](Announcer &to) {
        for (const auto &[line, values] : lines) {
            to.say(line, values);
        }
    });
}

} // namespace drftpd
