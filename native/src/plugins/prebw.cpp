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
#include "prebw.h"

#include <algorithm>
#include <numeric>

namespace drftpd {

void PreBandwidth::load(Host &host) {
    reload();
    _master.commands.after("SITE PRE", 100, [this](Call &call, Reply &) {
        if (!call.released.empty() && _master.isAnnouncing()) {
            afterPre(call.released);
        }
    });
    _master.commands.after("RETR", 10, [this](Call &call, Reply &reply) {
        if (reply.code == 226 && call.transfer) {
            afterDownload(call);
        }
    });
    host.every(std::chrono::seconds(1), [this] { measure(); });
}

void PreBandwidth::reload() {
    Properties config = Properties::loadConfig("plugins/prebw.conf");
    std::vector<Schedule> schedules;
    for (int i = 1; !config.get(std::to_string(i) + ".times", "").empty(); i++) {
        const std::string number = std::to_string(i) + ".";
        try {
            Schedule schedule;
            for (const std::string &pause : split(config.get(number + "times", ""), ',')) {
                schedule.pauses.push_back(int(std::clamp<int64_t>(parseLong(trim(pause)), 0, 24 * 60 * 60)));
            }
            std::vector<std::string> sizes = split(config.get(number + "interval", "*"), ':');
            if (trim(sizes[0]) != "*") {
                schedule.aboveBytes = parseLong(trim(sizes[0])) * 1024 * 1024;
                if (sizes.size() > 1 && trim(sizes[1]) != "*") {
                    schedule.mostBytes = parseLong(trim(sizes[1])) * 1024 * 1024;
                }
            }
            if (std::string count = trim(config.get(number + "count.avg", "*")); count != "*") {
                schedule.averaged = size_t(std::max<int64_t>(1, parseLong(count)));
            }
            schedules.push_back(std::move(schedule));
        } catch (const std::invalid_argument &e) {
            logError("prebw.conf: the lines with " + number + " are skipped: " + e.what());
        }
    }
    std::set<std::string, IgnoreCaseLess> sections;
    for (const std::string &name : split(replaced(config.get("sections", "*"), ";", ","), ',')) {
        if (!trim(name).empty()) {
            sections.insert(trim(name));
        }
    }
    if (sections.count("*")) {
        sections.clear();
    }
    std::optional<Pattern> excluded;
    try {
        excluded.emplace(config.get("exclude", ""));
    } catch (const PatternError &e) {
        logError(std::string("prebw.conf, exclude: ") + e.what());
    }
    int64_t most = 3;
    try {
        most = std::max<int64_t>(0, parseLong(trim(config.get("prebw.leechtop.count", "3"))));
    } catch (const std::invalid_argument &) {
        logWarn("prebw.conf: prebw.leechtop.count is not a number, using 3");
    }
    std::lock_guard lock(_mutex);
    _schedules = std::move(schedules);
    _sections = std::move(sections);
    _excluded = std::move(excluded);
    _countsOnlyRelease = config.isTrue("real.speed", false);
    _mostDownloaders = size_t(most);
}

void PreBandwidth::afterPre(const std::string &path) {
    std::optional<Entry> release = _master.vfs.find(path);
    std::optional<Section> section = _master.sections()->of(path);
    std::lock_guard lock(_mutex);
    if (!release || (!_sections.empty() && !(section && _sections.count(section->name)))
            || (_excluded && _excluded->matches(release->name))) {
        return;
    }
    for (const Schedule &schedule : _schedules) {
        if (release->size > schedule.aboveBytes && release->size <= schedule.mostBytes) {
            _watches.push_back({path, schedule, nowMillis() + int64_t(schedule.pauses[0]) * 1000, 0, {}, {}});
        }
    }
}

void PreBandwidth::afterDownload(const Call &call) {
    const FinishedTransfer &transfer = *call.transfer;
    std::lock_guard lock(_mutex);
    for (Watch &watch : _watches) {
        if (!transfer.path.starts_with(watch.path + "/")) {
            continue;
        }
        auto it = std::find_if(watch.downloaders.begin(), watch.downloaders.end(),
                               [&](const Downloader &downloader) { return downloader.name == call.user; });
        if (it == watch.downloaders.end()) {
            it = watch.downloaders.insert(it, {call.user, call.account().group, 0, 0, {}});
        }
        it->files++;
        it->bytes += transfer.bytes;
        it->speeds.push_back(transfer.millis > 0 ? transfer.bytes * 1000 / transfer.millis : 0);
    }
}

int64_t PreBandwidth::speedOf(const std::string &path) const {
    if (!_countsOnlyRelease) {
        return _master.slaves.status().downloadSpeed;
    }
    int64_t speed = 0;
    for (const auto &session : _master.sessions()) {
        Session::Info info = session->info();
        speed += info.direction == Direction::Download && info.file.starts_with(path + "/") ? info.speed : 0;
    }
    return speed;
}

void PreBandwidth::measure() {
    std::vector<Watch> ended;
    std::unique_lock lock(_mutex);
    for (auto watch = _watches.begin(); watch != _watches.end();) {
        const std::vector<int> &pauses = watch->schedule.pauses;
        if (nowMillis() < watch->next) {
            ++watch;
            continue;
        }
        watch->seconds += pauses[watch->speeds.size()];
        watch->speeds.emplace_back(watch->seconds, speedOf(watch->path));
        if (watch->speeds.size() < pauses.size()) {
            watch->next += int64_t(pauses[watch->speeds.size()]) * 1000;
            ++watch;
        } else {
            ended.push_back(std::move(*watch));
            watch = _watches.erase(watch);
        }
    }
    size_t most = _mostDownloaders;
    lock.unlock();
    for (Watch &watch : ended) {
        announce(std::move(watch), most);
    }
}

void PreBandwidth::announce(Watch watch, size_t mostDownloaders) const {
    std::stable_sort(watch.downloaders.begin(), watch.downloaders.end(),
                     [](const Downloader &a, const Downloader &b) { return a.bytes > b.bytes; });
    std::set<std::string> groups;
    int64_t bytes = 0;
    for (const Downloader &downloader : watch.downloaders) {
        groups.insert(downloader.group);
        bytes += downloader.bytes;
    }
    std::vector<int64_t> speeds;
    for (const auto &[seconds, speed] : watch.speeds) {
        speeds.push_back(speed);
    }
    std::sort(speeds.rbegin(), speeds.rend());
    size_t averaged = std::min(speeds.size(), watch.schedule.averaged);
    int64_t average = std::accumulate(speeds.begin(), speeds.begin() + int64_t(averaged), int64_t(0)) / int64_t(averaged);
    const Values values{{"dir", nameOf(watch.path)}, {"users", std::to_string(watch.downloaders.size())},
            {"groups", std::to_string(groups.size())}, {"bytes", formatBytes(bytes)},
            {"messuretime", std::to_string(watch.seconds)}, {"bwavg", formatBytes(average) + "/s"},
            {"bwtop", formatBytes(speeds[0]) + "/s"}};
    _master.announce("prebw", watch.path, [values, watch, mostDownloaders](Announcer &to) {
        Values all = values;
        all.insert({{"section", to.section}, {"sectioncolor", to.sectionColor}});
        std::string separator = " " + trim(to.format("prebw.bw.separator", all)) + " ", measured, users;
        for (const auto &[seconds, speed] : watch.speeds) {
            measured += (measured.empty() ? "" : separator) + to.format("prebw.bw.format",
                    {{"time", std::to_string(seconds) + "s"}, {"speed", formatBytes(speed) + "/s"}});
        }
        if (watch.downloaders.empty() && mostDownloaders > 0) {
            users = to.format("prebw.leechtop.empty", all);
        }
        for (size_t i = 0; i < std::min(watch.downloaders.size(), mostDownloaders); i++) {
            const Downloader &downloader = watch.downloaders[i];
            const std::vector<int64_t> &s = downloader.speeds;
            Values line = all;
            line["username"] = downloader.name;
            line["group"] = downloader.group;
            line["bytes"] = formatBytes(downloader.bytes);
            line["files"] = std::to_string(downloader.files);
            line["avgspeed"] = formatBytes(std::accumulate(s.begin(), s.end(), int64_t(0)) / int64_t(s.size())) + "/s";
            line["topspeed"] = formatBytes(*std::max_element(s.begin(), s.end())) + "/s";
            users += to.format("prebw.leechtop.format", line);
        }
        all["bw"] = measured;
        all["leechtop"] = users;
        to.say("prebw.announce", all);
    });
}

} // namespace drftpd
