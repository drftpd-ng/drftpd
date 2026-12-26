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
#include "raceannouncer.h"

#include "zipscript.h"

#include <algorithm>

namespace drftpd {

namespace {

constexpr int64_t END_MEMORY = 5000, REFUSAL_MEMORY = 60000; // milliseconds
constexpr size_t MOST_PROGRESSES = 500;

int number(const Properties &config, const std::string &key, int fallback) {
    try {
        std::string text = trim(config.get(key, ""));
        return text.empty() ? fallback : int(std::clamp<int64_t>(parseLong(text), 0, INT32_MAX));
    } catch (const std::invalid_argument &) {
        logWarn(key + " in zipscript.conf is not a number, using " + std::to_string(fallback));
        return fallback;
    }
}

std::string perSecond(int64_t bytes) {
    return formatBytes(bytes) + "/s";
}

std::string sectionOf(const Master &master, const std::string &directory) {
    std::optional<Section> section = master.sections()->of(directory);
    return section ? section->name : "";
}

/** Whether the configuration lets a release of one uploader be announced. */
bool isRaceOrAllowed(const RaceAnnouncer::Upload &upload, const Properties &config) {
    return config.isTrue("announce.norace", true) || Releases::users(upload.files).size() > 1;
}

} // namespace

std::vector<std::string> kindsOfTexts(const std::string &fileName, const std::string &mp3Encoding) {
    static const std::set<std::string> video{"avi", "mkv", "mp4", "m4v", "mpg", "mpeg", "wmv", "mov", "vob", "m2ts",
            "ts", "iso"};
    static const std::set<std::string> audio{"m4a", "ogg", "opus", "wav", "aac", "wma", "ape"};
    size_t dot = fileName.rfind('.');
    std::string extension = dot == std::string::npos ? "" : lowerCase(fileName.substr(dot + 1));
    if (extension == "mp3") {
        std::string encoding = lowerCase(trim(mp3Encoding));
        return encoding == "cbr" || encoding == "vbr" ? std::vector<std::string>{"mp3." + encoding, "mp3", "audio"}
                                                      : std::vector<std::string>{"mp3", "audio"};
    }
    if (extension == "flac") {
        return {"flac", "audio"};
    }
    bool isVolume = (extension.size() == 3 || extension.size() == 4) && extension[0] == 'r'
            && extension.find_first_not_of("0123456789", 1) == std::string::npos;
    return audio.count(extension) ? std::vector<std::string>{"audio"}
            : extension == "rar" || isVolume ? std::vector<std::string>{"rar"}
            : video.count(extension) ? std::vector<std::string>{"video"}
            : extension == "zip" ? std::vector<std::string>{"zip"} : std::vector<std::string>{};
}

/** The texts for one upload, and the values that they all have. */
struct RaceAnnouncer::Texts {
    Texts(Master &master, const Upload &upload, const Properties &config, const RaceNames &names);

    /** Says it with the text for this kind of file, if there is one. */
    static void say(Announcer &to, const std::vector<std::string> &kinds, const std::string &key, const Values &values) {
        for (const std::string &kind : kinds) {
            if (to.hasText(key + "." + kind)) {
                return to.say(key + "." + kind, values);
            }
        }
        to.say(key, values);
    }
    void announce(Master &master, const std::string &type, Values values) const {
        std::string key = prefix + type;
        master.announce(type, directory, [key, kinds = kinds, values = std::move(values)](Announcer &to) {
            say(to, kinds, key, values);
        });
    }
    /** The user as the group members and others may see them. */
    Values nameValues(Master &master, const std::string &user, const std::string &start) const;

    const RaceNames &names;
    std::string directory, prefix, section;
    std::vector<std::string> kinds;
    Values ofFile, ofRelease;
};

RaceAnnouncer::Texts::Texts(Master &master, const Upload &upload, const Properties &config, const RaceNames &raceNames)
    : names(raceNames), directory(parentOf(upload.file.path)), prefix(upload.isZip ? "zip." : "sfv."),
      section(sectionOf(master, directory)) {
    if (config.isTrue("irc.themes.bytype", false)) {
        kinds = kindsOfTexts(upload.file.name, upload.mp3Encoding);
    }
    Entry release = master.vfs.get(directory);
    int64_t start = release.lastModified, now = nowMillis();
    bool isFirst = true;
    for (const Entry &entry : master.vfs.list(directory)) {
        if (entry.isFile()) {
            start = isFirst ? entry.lastModified : std::min(start, entry.lastModified);
            isFirst = false;
        }
    }
    int64_t elapsed = std::max<int64_t>(now - start, 0);
    Racer all = Releases::sum(upload.files);
    int64_t totalSpeed = all.millis > 0 ? all.bytes / all.millis * 1000 : 0;
    auto values = [&](const Entry &entry, int64_t speed) {
        Values v{{"size", formatBytes(release.size)}, {"file", entry.name}, {"speed", perSecond(speed)},
                {"secondstocomplete", formatDuration(elapsed)},
                {"averagespeed", elapsed < 1000 ? "n/a" : perSecond(entry.size / (elapsed / 1000))},
                {"totalfiles", std::to_string(upload.status.total)}, {"totalsize", formatBytes(all.bytes)},
                {"totalspeed", formatBytes(totalSpeed)}};
        v.merge(nameValues(master, upload.user, ""));
        return v;
    };
    ofFile = values(upload.file, upload.file.transferTime > 0 ? upload.file.size / upload.file.transferTime * 1000 : 0);
    ofRelease = values(release, 0);
}

Values RaceAnnouncer::Texts::nameValues(Master &master, const std::string &user, const std::string &start) const {
    std::optional<User> account = master.accounts.user(user);
    std::string group = account ? account->group : "";
    return {{start + "user", names.user(user, group, section)}, {start + "group", names.groupOf(user, group, section)}};
}

bool RaceAnnouncer::setFlag(const Upload &upload, const std::string &name) {
    const std::string owner = upload.isZip ? "org.drftpd.zipscript.master.zip.ZipAnnouncer"
                                           : "org.drftpd.zipscript.master.sfv.SFVAnnouncer";
    const std::string directory = parentOf(upload.file.path), key = (upload.isZip ? "zip_" : "sfv_") + name;
    if (_master.vfs.metadata(directory, owner, key)) {
        return false;
    }
    _master.vfs.setMetadata(directory, owner, key, Json(true));
    return true;
}

void RaceAnnouncer::uploaded(const Upload &upload, const Properties &config, const RaceNames &names) {
    if (upload.status.total <= 0 || upload.files.empty() || !_master.isAnnouncing()) {
        return;
    }
    const ReleaseStatus &status = upload.status;
    const std::string directory = parentOf(upload.file.path);
    std::lock_guard lock(_mutex);
    std::erase_if(_ended, [](const auto &ended) { return nowMillis() - ended.second > END_MEMORY; });
    Texts texts(_master, upload, config, names);

    bool isStart = status.total > 1 && (upload.isZip ? status.available() == 1
                                                     : status.available() >= 1 && !_ended.count(directory)
                                                             && setFlag(upload, "first"));
    if (isStart) {
        announceStart(upload, texts);
        return announceProgress(upload, config, texts);
    }
    bool isNew = std::none_of(upload.files.begin(), upload.files.end(), [&](const Entry &file) {
        return file.path != upload.file.path && file.user == upload.user && file.transferTime > 0;
    });
    if (status.present != 1 && isNew) {
        announceJoin(upload, texts);
    }
    if (status.missing() <= 0) {
        if (_ended.emplace(directory, nowMillis()).second) {
            for (const char *key : {"sfv_first", "sfv_halfway", "sfv_complete"}) {
                _master.vfs.setMetadata(directory, "org.drftpd.zipscript.master.sfv.SFVAnnouncer", key, std::nullopt);
            }
            _master.vfs.setMetadata(directory, "org.drftpd.zipscript.master.zip.ZipAnnouncer", "zip_halfway",
                                    std::nullopt);
            if (isRaceOrAllowed(upload, config)) {
                announceEnd(upload, config, texts);
            }
        }
    } else if (status.missing() <= status.total / 2 && !_ended.count(directory)
            && status.total >= number(config, "halfway.min.files", 4)
            && _master.vfs.get(directory).size >= int64_t(number(config, "halfway.min.size", 0)) * 1024 * 1024
            && isRaceOrAllowed(upload, config) && setFlag(upload, "halfway")) {
        announceHalfway(upload, texts);
    }
    announceProgress(upload, config, texts);
}

void RaceAnnouncer::announceStart(const Upload &upload, const Texts &texts) {
    int64_t largest = 0;
    for (const Entry &file : upload.files) {
        largest = std::max(largest, file.size);
    }
    Values values = texts.ofFile;
    values["files"] = std::to_string(upload.status.total);
    values["expectedsize"] = formatBytes(largest * upload.status.total);
    texts.announce(_master, "store.first", std::move(values));
}

void RaceAnnouncer::announceJoin(const Upload &upload, const Texts &texts) {
    Values values = texts.ofFile;
    values["filesleft"] = std::to_string(upload.status.missing());
    values["percentdone"] = std::to_string(percentOf(upload.status.present, upload.status.total)) + "%";
    texts.announce(_master, "store.race", std::move(values));
}

namespace {

Values leaderValues(const RaceAnnouncer::Upload &upload) {
    Racer leader = Releases::users(upload.files).front();
    return {{"leadspeed", perSecond(leader.speed())}, {"leadfiles", std::to_string(leader.files)},
            {"leadsize", formatBytes(leader.bytes)},
            {"leadpercent", std::to_string(percentOf(leader.files, upload.status.total)) + "%"},
            {"filesleft", std::to_string(upload.status.missing())}};
}

} // namespace

void RaceAnnouncer::announceHalfway(const Upload &upload, const Texts &texts) {
    Values values = leaderValues(upload);
    values.merge(texts.nameValues(_master, Releases::users(upload.files).front().name, "lead"));
    values.insert(texts.ofRelease.begin(), texts.ofRelease.end());
    texts.announce(_master, "store.halfway", std::move(values));
}

std::string RaceAnnouncer::place(const User &user, bool isUpload, TransferCounts::Period period) const {
    auto bytes = [&](const User &u) { return (isUpload ? u.uploaded : u.downloaded).bytes[period]; };
    std::vector<User> users = _master.accounts.users();
    return std::to_string(1 + std::count_if(users.begin(), users.end(), [&](const User &other) {
        return bytes(other) > bytes(user);
    }));
}

void RaceAnnouncer::announceEnd(const Upload &upload, const Properties &config, const Texts &texts) {
    std::vector<Racer> users = Releases::users(upload.files), groups = Releases::groups(upload.files);
    const std::string key = texts.prefix + "store.complete";
    Racer all = Releases::sum(upload.files);
    Values values = texts.ofRelease;
    values["racers"] = std::to_string(users.size());
    values["groups"] = std::to_string(groups.size());
    values["files"] = std::to_string(upload.status.total);
    values["size"] = formatBytes(all.bytes);
    values["speed"] = perSecond(all.speed());
    std::vector<std::pair<std::string, Values>> lines{{key, values}};
    auto positionOf = [&](size_t position, const Racer &racer) {
        Values line = values;
        line["position"] = std::to_string(position);
        line["files"] = std::to_string(racer.files);
        line["size"] = formatBytes(racer.bytes);
        line["speed"] = perSecond(racer.speed());
        line["percent"] = std::to_string(percentOf(racer.files, upload.status.total)) + "%";
        return line;
    };
    // At least one of each, as there is a line for the end
    size_t position = 1, mostUsers = size_t(std::max(1, number(config, "irc." + texts.prefix + "maxusers", 10)));
    size_t mostGroups = size_t(std::max(1, number(config, "irc." + texts.prefix + "maxgroups", 10)));
    for (const Racer &racer : users) {
        std::optional<User> user = _master.accounts.user(racer.name);
        if (!user || position > mostUsers) {
            continue;
        }
        Values line = positionOf(position++, racer);
        for (const auto &[name, value] : texts.nameValues(_master, user->name, "")) {
            line[name] = value;
        }
        for (const auto &[period, name] : {std::pair(TransferCounts::All, "al"), std::pair(TransferCounts::Month, "month"),
                                           std::pair(TransferCounts::Week, "wk"), std::pair(TransferCounts::Day, "day")}) {
            line[std::string(name) + "up"] = place(*user, true, period);
            line[std::string(name) + "dn"] = place(*user, false, period);
        }
        lines.emplace_back(key + ".racer", std::move(line));
    }
    lines.emplace_back(key + ".group.header", values);
    position = 1;
    for (const Racer &racer : groups) {
        if (position <= mostGroups) {
            Values line = positionOf(position++, racer);
            line["group"] = texts.names.group(racer.name, texts.section);
            lines.emplace_back(key + ".group", std::move(line));
        }
    }
    _master.announce("store.complete", texts.directory, [lines, kinds = texts.kinds](Announcer &to) {
        for (const auto &[lineKey, line] : lines) {
            Texts::say(to, kinds, lineKey, line);
        }
    });
}

void RaceAnnouncer::announceProgress(const Upload &upload, const Properties &config, const Texts &texts) {
    if (upload.status.present < 2 || upload.status.total < 2 || !isProgressDue(upload, config)) {
        return;
    }
    Values values = leaderValues(upload);
    values.merge(texts.nameValues(_master, Releases::users(upload.files).front().name, "lead"));
    values["files"] = std::to_string(upload.status.total);
    values["filesdone"] = std::to_string(upload.status.present);
    values["percentdone"] = std::to_string(percentOf(upload.status.present, upload.status.total)) + "%";
    values["racespeed"] = perSecond(Releases::sum(upload.files).speed());
    values.insert(texts.ofFile.begin(), texts.ofFile.end());
    std::string key = texts.prefix + "store.update";
    _master.announce("store.update", texts.directory, [key, kinds = texts.kinds, values](Announcer &to) {
        if (to.hasText(key)) { // older themes do not have it
            Texts::say(to, kinds, key, values);
        }
    });
}

bool RaceAnnouncer::isProgressDue(const Upload &upload, const Properties &config) {
    int files = number(config, "irc.update.files", 0), percent = std::min(100, number(config, "irc.update.percent", 0));
    int present = upload.status.present, total = upload.status.total;
    std::string directory = parentOf(upload.file.path);
    if (files == 0 && percent == 0) {
        return false;
    }
    if (present >= total) {
        _progress.erase(directory);
        return false;
    }
    if (!_progress.count(directory) && _progress.size() >= MOST_PROGRESSES) {
        _progress.erase(std::min_element(_progress.begin(), _progress.end(), [](const auto &a, const auto &b) {
            return a.second.touched < b.second.touched;
        }));
    }
    Progress &last = _progress[directory];
    int64_t now = last.touched = nowMillis();
    int percentNow = int(int64_t(present) * 100 / total);
    if (present < last.files || percentNow < last.percent) { // some were deleted
        last.files = std::min(last.files, present);
        last.percent = std::min(last.percent, percentNow);
        return false;
    }
    bool isFarther = (files > 0 && present - last.files >= files)
            || (percent > 0 && percentNow - last.percent >= percent);
    if (!isFarther || (last.announced != 0
            && now - last.announced < int64_t(number(config, "irc.update.interval", 60)) * 1000)) {
        return false;
    }
    last = {present, percentNow, now, now};
    return true;
}

void RaceAnnouncer::badFile(Problem problem, const std::string &path, const std::string &user,
                            const std::string &detail, const RaceNames &names) {
    if (problem == Problem::NotInSfv) { // clients try again and again
        std::lock_guard lock(_mutex);
        std::erase_if(_refused, [](const auto &refused) { return nowMillis() - refused.second >= REFUSAL_MEMORY; });
        if (!_refused.emplace(path, nowMillis()).second) {
            return;
        }
    }
    static const std::map<Problem, std::pair<const char *, const char *>> texts{
            {Problem::Checksum, {"crc", "BAD_CRC"}}, {Problem::Empty, {"zero", "ZERO_BYTE"}},
            {Problem::NotInSfv, {"notinsfv", "NOT_IN_SFV"}}, {Problem::Other, {"other", "OTHER"}}};
    const auto &[key, reason] = texts.at(problem);
    std::string directory = parentOf(path), section = sectionOf(_master, directory);
    std::optional<User> account = _master.accounts.user(user);
    std::string group = account ? account->group : "";
    Values values{{"user", names.user(user, group, section)}, {"group", names.groupOf(user, group, section)},
            {"file", nameOf(path)}, {"reason", reason}, {"detail", detail}};
    _master.announce("store.bad", directory, [key = std::string("zipscript.badfile.") + key, values](Announcer &to) {
        to.say(key, values);
    });
}

} // namespace drftpd
