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

#include "autofreespace.h"

#include <algorithm>
#include <iterator>
#include <sstream>

namespace drftpd {

// ---- the configuration ----

void AutoFreeSpace::load(Host &host) {
    reload();
    _master.commands.before("SITE DELSLAVE", 100, [this](Call &call) -> std::optional<Reply> {
        std::vector<std::string> words = call.words();
        const std::vector<std::string> excluded = settings()->excludedSlaves;
        if (!words.empty() && std::find(excluded.begin(), excluded.end(), words[0]) != excluded.end()) {
            return Reply(550, "Slave " + words[0]
                    + " is still referenced in AutoFreeSpace configuration, not allowing delete");
        }
        return std::nullopt;
    });
    host.every(std::chrono::seconds(1), [this] {
        auto settings = this->settings();
        {
            std::lock_guard lock(_mutex);
            if (settings->mode == Mode::Disabled || nowMillis() < _next) {
                return;
            }
        }
        clean();
        std::lock_guard lock(_mutex);
        _next = nowMillis() + _settings->cycle;
    });
}

void AutoFreeSpace::reload() {
    Properties config = Properties::loadConfig("plugins/autofreespace.conf");
    Settings settings{};
    std::string mode = trim(config.get("mode", "disabled"));
    if (equalsIgnoreCase(mode, "date") || equalsIgnoreCase(mode, "space")) {
        settings.mode = equalsIgnoreCase(mode, "date") ? Mode::Date : Mode::Space;
    } else if (!equalsIgnoreCase(mode, "disabled")) {
        logError("autofreespace.conf: there is no mode " + mode + ", nothing is deleted");
    }
    settings.onlyAnnounces = config.isTrue("announce.only", false);
    settings.keepFree = parseBytes(trim(config.get("keepFree", "100GB")));
    settings.cycle = parseMinutes(trim(config.get("cycleTime", "1440")));
    settings.maxIterations = int(parseLong(trim(config.get("max.iterations", "5"))));
    if (settings.cycle <= 0) {
        throw std::runtime_error("autofreespace.conf: cycleTime must be at least 1");
    }
    std::istringstream slaves(config.get("excluded.slaves", ""));
    settings.excludedSlaves.assign(std::istream_iterator<std::string>(slaves), {});
    for (int i = 1; auto name = config.find("excluded.file." + std::to_string(i)); i++) {
        settings.excludedNames.emplace_back(*name);
    }
    int count = 0;
    for (;; count++) {
        std::string number = std::to_string(count + 1);
        if (!config.find(number + ".section") && !config.find(number + ".path")) {
            break;
        }
        std::optional<Place> place = placeFrom(config, number, settings.mode);
        if (place && !place->section.empty() && !_master.sections()->named(place->section, _master.vfs)) {
            logError("autofreespace.conf: number " + number + " is skipped, there is no section " + place->section);
        } else if (place) {
            settings.places.push_back(*place);
        }
    }
    settings.allSections = settings.mode == Mode::Space && count == 0 && config.isTrue("wipe.all.sections", false);
    if (settings.mode == Mode::Space && settings.places.empty() && !settings.allSections) {
        logWarn("autofreespace.conf has no usable section or path, nothing is deleted");
    }
    std::lock_guard lock(_mutex);
    _next = nowMillis() + settings.cycle;
    _settings = std::make_shared<const Settings>(std::move(settings));
}

std::optional<AutoFreeSpace::Place> AutoFreeSpace::placeFrom(const Properties &config, const std::string &number,
                                                             Mode mode) {
    auto skipped = [&](const std::string &why) {
        logError("autofreespace.conf: number " + number + " is skipped, " + why);
        return std::nullopt;
    };
    Place place{trim(config.get(number + ".section", "")), trim(config.get(number + ".path", "")), -1};
    try {
        place.wipeAfter = parseLong(trim(config.get(number + ".wipeAfter", ""))) * 60000;
    } catch (const std::invalid_argument &) {
    }
    if (place.wipeAfter < 0 && mode == Mode::Date) { // without an age, everything would be old enough
        return skipped("wipeAfter is missing or wrong");
    }
    if (config.find(number + ".path")) {
        // The root would make a release of each top directory
        bool usable = false;
        for (const std::string &part : split(place.path, '/')) {
            if (part == "." || part == "..") {
                return skipped("the path has " + part);
            }
            usable = usable || !part.empty();
        }
        if (!usable) {
            return skipped("the path is the root");
        }
        place.section.clear();
    } else if (place.section.empty()) {
        return skipped("the section has no name");
    }
    return place;
}

std::shared_ptr<const AutoFreeSpace::Settings> AutoFreeSpace::settings() const {
    std::lock_guard lock(_mutex);
    return _settings;
}

// ---- what is deleted ----

void AutoFreeSpace::clean() {
    auto settings = this->settings();
    std::set<std::string> announced;
    for (const SlavePtr &slave : _master.slaves.available()) {
        const std::vector<std::string> &excluded = settings->excludedSlaves;
        if (_master.isShuttingDown() || slave->isRemerging()
                || std::find(excluded.begin(), excluded.end(), slave->name()) != excluded.end()) {
            continue;
        }
        try {
            if (settings->mode == Mode::Date) {
                cleanByDate(*settings, *slave, announced);
            } else {
                cleanBySpace(*settings, *slave, announced);
            }
        } catch (const VfsError &e) { // changed meanwhile
            logDebug("Autofreespace stopped with " + slave->name() + ": " + e.what());
        }
    }
}

void AutoFreeSpace::cleanByDate(const Settings &settings, const Slave &slave, std::set<std::string> &announced) const {
    for (int i = 0; i < settings.maxIterations; i++) {
        std::optional<Entry> release = oldest(settings, slave.name(), announced);
        if (!release) {
            return;
        }
        if (settings.onlyAnnounces) {
            announced.insert(release->name);
            logInfo("Autofreespace would delete " + release->path + ", which " + slave.name() + " has");
        } else {
            _master.files.remove(*release);
            logInfo("Autofreespace deleted " + release->path + ", which " + slave.name() + " had");
        }
        announce(slave, release);
    }
}

void AutoFreeSpace::cleanBySpace(const Settings &settings, const Slave &slave, std::set<std::string> &announced) const {
    std::optional<SlaveStatus> status = slave.status();
    if (!status || status->free > settings.keepFree) {
        return;
    }
    logInfo("Autofreespace: " + slave.name() + " has only " + formatBytes(status->free) + " left");
    announce(slave, std::nullopt);
    if (settings.onlyAnnounces) {
        return;
    }
    for (int i = 0; i < settings.maxIterations && status && status->free <= settings.keepFree; i++) {
        std::optional<Entry> release = oldest(settings, slave.name(), announced);
        if (!release) {
            return;
        }
        int64_t size = sizeOn(*release, slave.name());
        _master.files.remove(*release);
        logInfo("Autofreespace deleted " + release->path + " with " + formatBytes(size) + " on " + slave.name());
        announce(slave, release);
        if (size == 0) {
            return; // more of these would not help
        }
        status = slave.status();
    }
}

std::vector<std::string> AutoFreeSpace::directories(const Place &place) const {
    if (!place.section.empty()) {
        std::optional<Section> section = _master.sections()->named(place.section, _master.vfs);
        return section ? std::vector<std::string>{section->path} : std::vector<std::string>{};
    }
    std::vector<std::string> found{"/"};
    for (const std::string &part : split(place.path, '/')) {
        if (part.empty()) {
            continue;
        }
        std::vector<std::string> below;
        for (const std::string &directory : found) {
            if (part != "*") {
                std::optional<Entry> entry = _master.vfs.find(resolvePath(directory, part));
                if (entry && entry->isDirectory()) {
                    below.push_back(entry->path);
                }
                continue;
            }
            for (const Entry &entry : _master.vfs.list(directory)) {
                if (entry.isDirectory()) {
                    below.push_back(entry.path);
                }
            }
        }
        found = std::move(below);
    }
    return found;
}

std::optional<Entry> AutoFreeSpace::oldestIn(const Settings &settings, const std::string &directory,
                                             const std::string &slave) const {
    std::optional<Entry> oldest;
    for (Entry &entry : _master.vfs.list(directory)) {
        if ((oldest && entry.created >= oldest->created) || entry.isLink()
                || std::any_of(settings.excludedNames.begin(), settings.excludedNames.end(),
                               [&](const Pattern &pattern) { return pattern.matches(entry.name); })) {
            continue;
        }
        bool isThere = entry.isDirectory() ? _master.vfs.slaveFileCount(entry.path, slave) > 0
                : std::find(entry.slaves.begin(), entry.slaves.end(), slave) != entry.slaves.end();
        if (isThere) {
            oldest = std::move(entry);
        }
    }
    return oldest;
}

std::optional<Entry> AutoFreeSpace::oldest(const Settings &settings, const std::string &slave,
                                           const std::set<std::string> &announced) const {
    std::vector<Place> places = settings.places;
    if (settings.allSections) {
        for (const Section &section : _master.sections()->all(_master.vfs)) {
            places.push_back({section.name, "", 0});
        }
    }
    std::optional<Entry> oldest;
    for (const Place &place : places) {
        for (const std::string &directory : directories(place)) {
            if (directory == "/" || !_master.vfs.find(directory)) {
                continue;
            }
            std::optional<Entry> entry = oldestIn(settings, directory, slave);
            if (entry && (!oldest || entry->created < oldest->created) && !announced.count(entry->name)
                    && (settings.mode == Mode::Space || nowMillis() - entry->created > place.wipeAfter)) {
                oldest = std::move(entry);
            }
        }
    }
    return oldest;
}

void AutoFreeSpace::announce(const Slave &slave, const std::optional<Entry> &release) const {
    std::optional<SlaveStatus> status = slave.status();
    Values values{{"slave", slave.name()}, {"slavesize", status ? formatBytes(status->free) : ""}};
    if (release) {
        values.insert({{"path", release->path}, {"dir", release->name}, {"size", formatBytes(release->size)},
                {"date", formatTime(release->lastModified, "%D %-I:%M%p")}});
    }
    _master.announce("autofreespace", "", [values, isRelease = release.has_value()](Announcer &to) {
        to.say(isRelease ? "afs.delete" : "afs.announce", values);
    });
}

int64_t AutoFreeSpace::sizeOn(const Entry &release, const std::string &slave) const {
    int64_t size = 0;
    _master.files.walk(release, [&](const Entry &entry) {
        if (entry.isFile() && std::find(entry.slaves.begin(), entry.slaves.end(), slave) != entry.slaves.end()) {
            size += entry.size;
        }
    });
    return size;
}

} // namespace drftpd
