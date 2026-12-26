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
#include "raceleader.h"

#include "zipscript.h"

#include <algorithm>

namespace drftpd {

void RaceLeader::load(Host &) {
    reload();
    _master.commands.after("STOR", 12, [this](Call &call, Reply &reply) {
        if (reply.code == 226 && call.transfer) {
            try {
                afterUpload(call.transfer->path, call.user);
            } catch (const std::runtime_error &e) {
                logDebug("The leader in " + parentOf(call.transfer->path) + " is not known: " + e.what());
            }
        }
    });
}

void RaceLeader::reload() {
    Properties config = Properties::loadConfig("plugins/raceleader.conf");
    auto number = [&](const std::string &key, int64_t least, int64_t fallback) {
        std::string text = trim(config.get(key, ""));
        try {
            int64_t value = text.empty() ? fallback : parseLong(text);
            if (value >= least && value <= INT32_MAX) {
                return value;
            }
        } catch (const std::invalid_argument &) {
        }
        logWarn("raceleader.conf: " + key + "=" + text + " makes no sense, using " + std::to_string(fallback));
        return fallback;
    };
    std::lock_guard lock(_mutex);
    _memory = number("newleader.expire", 1, 30) * 60 * 1000;
    _leastFilesAhead = number("newleader.files.ahead", 0, 0);
    _leastBytes = number("newleader.min.size", 0, 0) * 1024 * 1024;
}

void RaceLeader::afterUpload(const std::string &path, const std::string &user) {
    constexpr int SMALLEST_RELEASE = 6; // files
    const std::string directory = parentOf(path);
    std::optional<Sfv> sfv = _releases.sfv(directory);
    if (!sfv || sfv->total() < SMALLEST_RELEASE || !sfv->entries.count(nameOf(path))) {
        return;
    }
    ReleaseStatus status = _releases.status(*sfv, directory);
    std::vector<Racer> racers = Releases::users(_releases.files(*sfv, directory));
    std::lock_guard lock(_mutex);
    std::erase_if(_races, [&](const auto &race) { return nowMillis() - race.second.started > _memory; });
    if (status.missing() <= 0 || racers.empty()) {
        _races.erase(directory);
        return;
    }
    const Racer &leader = racers.front();
    auto [race, isNew] = _races.try_emplace(directory, Race{leader.name, nowMillis()});
    std::string &previous = race->second.leader;
    if (isNew || racers.size() < 2 || leader.name != user || user == previous) {
        return;
    }
    auto before = std::find_if(racers.begin(), racers.end(), [&](const Racer &racer) { return racer.name == previous; });
    if (leader.files - (before == racers.end() ? 0 : before->files) < _leastFilesAhead || leader.bytes < _leastBytes) {
        return;
    }
    if (status.missing() != status.total / 2) { // there is a message about the leader at half time
        announce(directory, leader, previous, status);
    }
    previous = user;
}

void RaceLeader::announce(const std::string &directory, const Racer &leader, const std::string &previous,
                          const ReleaseStatus &status) const {
    std::optional<Section> section = _master.sections()->of(directory);
    RaceNames names(Properties::loadConfig("plugins/zipscript.conf"));
    auto shown = [&](const std::string &name) {
        std::optional<User> user = _master.accounts.user(name);
        return names.user(name, user ? user->group : "", section ? section->name : "");
    };
    Values values{{"path", directory}, {"filesleft", std::to_string(status.missing())}, {"leaduser", shown(leader.name)},
            {"prevuser", shown(previous)}, {"size", formatBytes(leader.bytes)}, {"files", std::to_string(leader.files)},
            {"speed", formatBytes(leader.speed())},
            {"percent", std::to_string(percentOf(leader.files, status.total))}};
    _master.announce("store.newraceleader", directory, [values](Announcer &to) {
        Values all = values;
        all["dir"] = to.path;
        to.say("store.newraceleader", all);
    });
}

} // namespace drftpd
