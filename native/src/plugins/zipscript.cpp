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

#include "zipscript.h"

#include "audiorules.h"
#include "zipscriptsettings.h"

#include <algorithm>

namespace drftpd {

namespace {

bool isSfv(const std::string &name) {
    return hasExtension(name, ".sfv");
}

std::string pathOf(const Call &call) {
    return call.master.files.place(call.session.directory(), call.argument);
}

std::string speedText(const Racer &racer) {
    return formatBytes(racer.speed()) + "/s";
}

/** The speed of all together, from whole seconds. */
std::string totalSpeed(const Racer &all) {
    return formatBytes(all.millis < 1000 ? 0 : all.bytes / (all.millis / 1000)) + "/s";
}

} // namespace

// ---- start ----

void Zipscript::load(Host &host) {
    reload();
    for (const char *protocol : {"ZipscriptProtocol", "ZipscriptZipProtocol", "ZipscriptMP3Protocol",
                                 "ZipscriptFlacProtocol"}) {
        _master.slaves.needProtocol(protocol);
    }
    Commands &commands = _master.commands;
    commands.before("STOR", 9, [this](Call &call) { return checkName(call); });
    commands.before("STOR", 10, [this](Call &call) { return checkUpload(call); });
    commands.before("RETR", 10, [this](Call &call) { return checkDownload(call); });
    commands.before("DELE", 10, [this](Call &call) { return checkDelete(call); });
    commands.before("SITE WIPE", 10, [this](Call &call) { return checkDelete(call); });
    commands.after("RETR", 10, [this](Call &call, Reply &reply) { afterDownload(call, reply); });
    commands.after("STOR", 10, [this](Call &call, Reply &reply) { afterUpload(call, reply); });
    commands.after("CWD", 10, [this](Call &call, Reply &reply) { afterDirectoryChange(call, reply); });
    commands.after("DELE", 10, [this](Call &call, Reply &) { afterDelete(call); });
    commands.after("SITE WIPE", 10, [this](Call &call, Reply &) { afterDelete(call); });
    commands.after("SITE FIND", 10, [this](Call &call, Reply &) { afterDelete(call); });
    commands.add("ZipscriptCommands.doSITE_RESCAN", [this](Call &call) { return rescan(call); });
    host.addToListings([this](const std::string &path, const std::vector<plugin::File> &) { return listing(path); });
}

void Zipscript::reload() {
    auto settings = std::make_shared<const Settings>(Properties::loadConfig("plugins/zipscript.conf"));
    releases.setLowercaseSfv(settings->isOn("sfv.lowercase"));
    std::lock_guard lock(_mutex);
    _settings = settings;
}

std::shared_ptr<const Zipscript::Settings> Zipscript::settings() const {
    std::lock_guard lock(_mutex);
    return _settings;
}

std::string Zipscript::sectionOf(const std::string &directory) const {
    std::optional<Section> section = _master.sections()->of(directory);
    return section ? section->name : "";
}

// ---- before an upload ----

std::optional<Reply> Zipscript::checkUpload(Call &call) {
    auto settings = this->settings();
    if (call.argument.empty()) {
        return std::nullopt;
    }
    std::string path = pathOf(call), directory = parentOf(path), name = nameOf(path);
    if (settings->isUnchecked(directory)) {
        return std::nullopt;
    }
    auto deny = [](const std::string &why) { return Reply(533, "Requested action not taken. " + why); };
    std::vector<Entry> content;
    try {
        content = _master.vfs.list(directory);
    } catch (const VfsError &) {
        return std::nullopt; // the command itself will say so
    }
    if (isSfv(name) && settings->deniesSfvBesides(path)) {
        for (const Entry &entry : content) {
            if (entry.isDirectory() && settings->deniesSfvNextTo(entry.name)) {
                return deny("Cannot Upload Due To Subdir");
            }
        }
    }
    auto first = [&](const char *extension) -> const Entry * {
        for (const Entry &entry : content) {
            if (entry.isFile() && hasExtension(entry.name, extension) && !equalsIgnoreCase(entry.name, name)) {
                return &entry;
            }
        }
        return nullptr;
    };
    if (hasExtension(name, ".nfo")) {
        if (const Entry *nfo = settings->isOn("nfo.deny.second") ? first(".nfo") : nullptr) {
            return deny("This release already has an NFO (" + nfo->name + "), a second NFO is not allowed.");
        }
        if (const Entry *zip = settings->isOn("nfo.deny.zipdir") ? first(".zip") : nullptr) {
            return deny("NFO files are not allowed in zip releases (" + zip->name + " is already here).");
        }
    }
    if (isSfv(name) && settings->isOn("sfv.deny.resume")) {
        if (call.session.plan.position > 0) {
            call.session.plan.position = 0;
            return deny("An SFV can not be resumed, upload it from the start.");
        }
        if (const Entry *sfv = first(".sfv")) {
            return deny("This release already has an SFV (" + sfv->name + "), multiple SFV files are not allowed.");
        }
    }

    bool isFree = settings->isAllowedWithoutSfv(name)
            || !settings->needsSfvFirst(directory, call.account(), _master.accounts);
    try {
        std::optional<Sfv> sfv = releases.sfv(directory);
        if (sfv && isSfv(name)) {
            return deny("Multiple SFV files not allowed.");
        }
        if (!sfv && !isFree) {
            return deny("You must upload sfv first.");
        }
        if (sfv && !isFree && settings->isOn("sfv.restrict.files") && !sfv->entries.count(name)) {
            if (!settings->isBanned(directory, name)) { // that has a reply of its own
                _announcer.badFile(RaceAnnouncer::Problem::NotInSfv, joinPath(directory, name), call.user, "",
                                   settings->names);
            }
            return deny("File not found in sfv.");
        }
    } catch (const std::runtime_error &e) {
        logInfo("The .sfv of " + directory + " can not be read, no check for the upload of " + name + ": " + e.what());
    }
    return std::nullopt;
}

std::optional<Reply> Zipscript::checkName(Call &call) const {
    std::string path = call.argument.empty() ? "" : pathOf(call);
    if (path.empty() || !settings()->isBanned(parentOf(path), nameOf(path))) {
        return std::nullopt;
    }
    return Reply(553, "Requested action not taken. File name is not allowed on this site.");
}

// ---- release rules ----

Zipscript::State Zipscript::stateOf(std::string directory) {
    constexpr int LEVELS = 3;
    try {
        for (int i = 0; i < LEVELS; i++, directory = parentOf(directory)) {
            std::vector<Entry> content = _master.vfs.list(directory);
            auto has = [&](const char *extension) {
                return std::any_of(content.begin(), content.end(), [&](const Entry &entry) {
                    return entry.isFile() && hasExtension(entry.name, extension);
                });
            };
            std::optional<ReleaseStatus> status;
            if (has(".sfv")) {
                std::optional<Sfv> sfv = releases.sfv(directory);
                status = sfv ? releases.status(*sfv, directory) : ReleaseStatus();
            } else if (has(".zip")) {
                std::optional<Diz> diz = releases.diz(directory);
                status = diz ? releases.status(*diz, directory) : ReleaseStatus();
            }
            if (status) {
                return status->total <= 0 ? State::Unknown
                        : status->missing() <= 0 ? State::Complete : State::Incomplete;
            }
            if (directory == "/") {
                break;
            }
        }
    } catch (const std::runtime_error &e) {
        logDebug("Whether " + directory + " is complete is not known: " + e.what());
    }
    return State::Unknown;
}

std::optional<Reply> Zipscript::checkDownload(Call &call) {
    if (call.argument.empty()) {
        return std::nullopt;
    }
    User user = call.account();
    try {
        Entry file = _master.files.follow(user, resolvePath(call.session.directory(), call.argument));
        std::string directory = parentOf(file.path);
        if (!file.isFile()
                || _master.permissions()->checkPath("downloadinc", &user, _master.accounts, directory, true)
                || stateOf(directory) != State::Incomplete) {
            return std::nullopt;
        }
    } catch (const VfsError &) {
        return std::nullopt;
    }
    return Reply(550, "Requested action not taken. Release is not complete yet.");
}

bool Zipscript::isDeletable(const User &user, const std::string &path) {
    std::string directory = parentOf(path);
    return _master.permissions()->checkPath("deletecomplete", &user, _master.accounts, directory, true)
            || stateOf(directory) != State::Complete;
}

std::optional<Reply> Zipscript::checkDelete(Call &call) {
    std::string name = call.argument;
    if (call.name == "SITE WIPE" && name.rfind("-r ", 0) == 0) {
        name = trim(name.substr(3));
    }
    if (name.empty()) {
        return std::nullopt;
    }
    User user = call.account();
    try {
        Entry entry = _master.files.get(user, resolvePath(call.session.directory(), name));
        bool isDeletableHere = isDeletable(user, entry.path);
        if (isDeletableHere && (!entry.isLink() || isDeletable(user, _master.vfs.follow(entry.path).path))) {
            return std::nullopt;
        }
    } catch (const VfsError &) {
        return std::nullopt;
    }
    return Reply(550, "Requested action not taken. Release is complete, it cannot be modified.");
}

// ---- after transfers ----

void Zipscript::afterDownload(Call &call, Reply &reply) {
    if (reply.code != 226 || !call.transfer || call.transfer->checksum == 0) {
        return;
    }
    const FinishedTransfer &transfer = *call.transfer;
    std::string directory = parentOf(transfer.path);
    if (settings()->isUnchecked(directory)) {
        return;
    }
    reply.add("Checksum from transfer: " + formatChecksum(transfer.checksum));
    if (transfer.resumed) {
        return;
    }
    try {
        std::optional<Sfv> sfv = releases.sfv(directory);
        auto entry = sfv ? sfv->entries.find(nameOf(transfer.path)) : decltype(sfv->entries.find(directory))();
        if (sfv && entry != sfv->entries.end()) {
            reply.add(entry->second == transfer.checksum
                              ? "checksum from transfer matched checksum in .sfv"
                              : "WARNING: checksum from transfer didn't match checksum in .sfv");
        }
    } catch (const SlaveUnavailable &) {
        reply.add("slave with .sfv offline, checksum not verified");
    } catch (const SlaveFailure &e) {
        reply.add(std::string("zipscript - SFV unavailable, IO error: ") + e.what() + ", checksum not verified");
    }
}

void Zipscript::afterUpload(Call &call, Reply &reply) {
    if (!call.transfer) {
        return;
    }
    auto settings = this->settings();
    const std::string path = call.transfer->path, directory = parentOf(path);
    std::optional<Entry> file = _master.vfs.find(call.transfer->file);
    bool isDone = reply.code == 226;
    if (file && file->isFile() && !settings->isUnchecked(directory)) {
        std::optional<bool> isGood;
        if (settings->isOn("stor.zip.integrity.check.enabled") && hasExtension(file->name, ".zip") && file->size > 0) {
            isGood = isGoodZip(*file, reply);
        }
        if (isGood && !*isGood) {
            remove(*file);
        } else if (isSfv(file->name)) {
            checkNewSfv(call, *file, reply);
        } else {
            checkAgainstSfv(call, *file, reply);
            file = _master.vfs.find(call.transfer->file);
            if (isGood && file) {
                announceRace(*file, call.user, true);
            }
        }
    }
    if (!isDone || !_master.vfs.find(directory)) {
        return;
    }
    if (settings->isOn("stor.racestats.enabled")) {
        addSfvRace(call, directory, reply);
    }
    for (Audio kind : {Audio::Flac, Audio::Mp3}) {
        file = _master.vfs.find(call.transfer->file);
        if (!file || !hasExtension(file->name, kind == Audio::Mp3 ? ".mp3" : ".flac")) {
            continue;
        }
        bool isFirst = !releases.knownAudio(kind, directory);
        if (deletesByAudioRules(kind, *file, reply)) {
            return;
        }
        try {
            std::optional<AudioInfo> info = releases.audio(kind, *file);
            if (info && isFirst) {
                Values values = audioValues(*info);
                values["path"] = nameOf(directory);
                _master.announce(kind == Audio::Mp3 ? "mp3" : "flac", directory, [kind, values](Announcer &to) {
                    to.say(kind == Audio::Mp3 ? "id3tag" : "vorbistag", values);
                });
            }
            if (info && info->isUseful() && settings->isOn(kind == Audio::Mp3 ? "stor.mp3info.enabled"
                                                                              : "stor.flacinfo.enabled")) {
                addAudio(call, kind, *info, true, reply);
            }
        } catch (const std::runtime_error &e) {
            logDebug("No audio information of " + path + ": " + e.what());
        }
    }
    if (settings->isOn("stor.zip.racestats.enabled")) {
        addZipRace(call, directory, reply);
    }
}

std::optional<bool> Zipscript::isGoodZip(const Entry &file, Reply &reply) {
    try {
        if (releases.isIntactZip(file)) {
            reply.add("Zip integrity check OK");
            return true;
        }
    } catch (const SlaveUnavailable &) {
        reply.add("No available slave found to perform zip integrity check");
        return std::nullopt;
    } catch (const SlaveFailure &e) {
        logWarn("The zip file " + file.path + " could not be checked: " + e.what());
        reply.add("Slave encountered an error whilst checking zip integrity");
        return std::nullopt;
    }
    logInfo("Deleting " + file.path + ", the zip file is damaged");
    reply.add("Zip integrity check failed, deleting file");
    return false;
}

void Zipscript::announceRace(const Entry &file, const std::string &user, bool isZip) {
    if (!_master.isAnnouncing()) {
        return;
    }
    const std::string directory = parentOf(file.path);
    try {
        RaceAnnouncer::Upload upload{file, user, {}, {}, isZip};
        if (std::optional<Sfv> sfv = isZip ? std::nullopt : releases.sfv(directory)) {
            upload.status = releases.status(*sfv, directory);
            upload.files = releases.files(*sfv, directory);
        } else if (std::optional<Diz> diz = isZip ? releases.diz(directory) : std::nullopt) {
            upload.status = releases.status(*diz, directory);
            upload.files = releases.zipFiles(directory);
        }
        if (std::optional<AudioInfo> audio = releases.knownAudio(Audio::Mp3, directory)) {
            upload.mp3Encoding = audio->encoding;
        }
        auto settings = this->settings();
        _announcer.uploaded(upload, settings->config, settings->names);
    } catch (const std::runtime_error &e) {
        logDebug("No message for IRC about the race in " + directory + ": " + e.what());
    }
}

void Zipscript::checkAgainstSfv(Call &call, const Entry &file, Reply &reply) {
    try {
        std::string directory = parentOf(file.path);
        std::optional<Sfv> sfv = releases.sfv(directory);
        if (!sfv) {
            return;
        }
        auto entry = sfv->entries.find(file.name);
        if (entry == sfv->entries.end()) {
            reply.add("zipscript - no entry in sfv for file");
            return;
        }
        if (file.size == 0 && entry->second != 0) {
            reply.add("0Byte File, Deleting...");
            _announcer.badFile(RaceAnnouncer::Problem::Empty, file.path, call.user, "", settings()->names);
            remove(file);
            return;
        }
        int64_t checksum = call.transfer->resumed ? releases.checksum(file) : call.transfer->checksum;
        if (checksum == 0) {
            reply.add("checksum match: SLAVE/SFV: DISABLED");
        } else if (checksum == entry->second) {
            reply.add("checksum match: SLAVE/SFV:" + formatChecksum(checksum));
            createReleaseFiles(*sfv, file, call.user);
            announceRace(file, call.user, false);
        } else {
            std::string checksums = "SLAVE: " + formatChecksum(checksum) + " SFV: " + formatChecksum(entry->second);
            reply.add("checksum mismatch: " + checksums);
            reply.add(" deleting file");
            _announcer.badFile(RaceAnnouncer::Problem::Checksum, file.path, call.user, checksums, settings()->names);
            reply.text = "Checksum mismatch, deleting file";
            remove(file);
        }
    } catch (const SlaveUnavailable &) {
        reply.add("zipscript - SFV unavailable, slave(s) with .sfv file is offline");
    } catch (const SlaveFailure &e) {
        logWarn("The .sfv for " + file.path + " can not be read: " + e.what());
        reply.add(std::string("zipscript - SFV unavailable, IO error: ") + e.what());
    }
}

void Zipscript::checkNewSfv(Call &call, const Entry &file, Reply &reply) {
    auto settings = this->settings();
    try {
        if (reply.code == 226 && settings->isOn("sfv.strict")) {
            std::string problem = releases.problemOfSfv(file);
            if (!problem.empty()) {
                logInfo("Deleting " + file.path + ", invalid sfv: " + problem);
                reply.add("invalid sfv: " + problem + " - deleting file");
                reply.text = "Invalid SFV, deleting file";
                _announcer.badFile(RaceAnnouncer::Problem::Other, file.path, call.user,
                                   "invalid sfv, " + problem + ", file deleted.", settings->names);
                remove(file);
                releases.forgetSfv(parentOf(file.path));
                return;
            }
        }
    } catch (const std::runtime_error &e) {
        logWarn(file.path + " can not be checked, keeping it: " + e.what());
    }
    if (settings->config.isTrue("sfv.check.existing", true)) {
        checkOlderFiles(file, reply);
    }
}

void Zipscript::checkOlderFiles(const Entry &sfvFile, Reply &reply) {
    std::string directory = parentOf(sfvFile.path);
    try {
        std::optional<Sfv> sfv = releases.sfv(directory);
        if (!sfv || !equalsIgnoreCase(sfv->fileName, sfvFile.name)) {
            return;
        }
        for (const Entry &file : releases.files(*sfv, directory)) {
            int64_t expected = sfv->entries.find(file.name)->second;
            if (file.uploading || file.checksum == expected || (file.checksum == 0 && file.size != 0)) {
                continue;
            }
            std::string checksums = " SLAVE: " + formatChecksum(file.checksum) + " SFV: " + formatChecksum(expected);
            logInfo("Deleting " + file.path + " uploaded before " + sfvFile.name + ": checksum mismatch" + checksums);
            reply.add("checksum mismatch: " + file.name + checksums + " - deleting file");
            _announcer.badFile(RaceAnnouncer::Problem::Checksum, file.path, file.user, checksums.substr(1),
                               settings()->names);
            revokeUpload(_master, file);
            remove(file);
        }
    } catch (const std::runtime_error &e) {
        logWarn("Files uploaded before " + sfvFile.path + " are not checked: " + e.what());
    }
}

void Zipscript::afterDelete(Call &call) {
    for (const Entry &entry : call.removed) {
        std::string directory = parentOf(entry.path);
        if (!entry.isFile() || !_master.vfs.find(directory)) {
            continue;
        }
        std::vector<Entry> left = _master.vfs.list(directory);
        auto wasLast = [&](const char *extension) {
            return hasExtension(entry.name, extension) && std::none_of(left.begin(), left.end(), [&](const Entry &e) {
                return hasExtension(e.name, extension);
            });
        };
        if (isSfv(entry.name)) {
            releases.forgetSfv(directory);
        } else if (wasLast(".zip")) {
            releases.forgetDiz(directory);
        } else if (wasLast(".mp3")) {
            releases.forgetAudio(Audio::Mp3, directory);
        } else if (wasLast(".flac")) {
            releases.forgetAudio(Audio::Flac, directory);
        }
    }
}

bool Zipscript::deletesByAudioRules(Audio kind, const Entry &file, Reply &reply) {
    std::string directory = parentOf(file.path);
    std::optional<Section> section = _master.sections()->of(directory);
    std::optional<AudioRules> rules = section ? AudioRules::load(settings()->config, section->name) : std::nullopt;
    if (!rules) {
        return false;
    }
    const char *extension = kind == Audio::Mp3 ? ".mp3" : ".flac";
    int count = 0;
    for (const Entry &entry : _master.vfs.list(directory)) {
        count += hasExtension(entry.name, extension);
    }
    if (count != 1) {
        return false; // only the first file decides
    }
    AudioInfo info;
    try {
        info = releases.audio(kind, file).value_or(AudioInfo());
        std::optional<AudioInfo> album = info.isUseful() ? std::nullopt : releases.audio(kind, directory);
        if (album && album->isUseful()) {
            info.genre = album->genre;
            info.year = album->year;
        }
    } catch (const std::runtime_error &e) {
        logDebug("The audio rules are not checked for " + file.path + ": " + e.what());
        return false;
    }
    int kilobits = kind == Audio::Mp3 && info.encoding != "VBR" ? info.bitrate / 1000 : 0;
    std::string problems = join(rules->problems(info.genre, info.year, kilobits), ", ");
    if (problems.empty()) {
        return false;
    }
    std::string release = AudioRules::releaseOf(file.path, section->current);
    bool deletes = rules->deletes() && !release.empty();
    logInfo("Audio rules of section " + section->name + " violated by " + file.path + ": " + problems
            + (deletes ? " (deleting release " + release + ")" : " (warning only)"));
    if (!deletes) {
        reply.add("Audio rules: " + problems + (rules->deletes()
                ? " (release not removed: not inside a release directory)." : " (warning only)."));
        return false;
    }
    remove(_master.vfs.get(release));
    reply.add("Audio rules: " + problems + ". Release rejected and removed.");
    return true;
}

// ---- files made for a complete release ----

void Zipscript::createReleaseFiles(const Sfv &sfv, const Entry &lastFile, const std::string &user) {
    auto settings = this->settings();
    bool makesList = settings->isOn("m3u.create.enabled"), makesStats = settings->isOn("racestats.file.enabled");
    std::string directory = parentOf(lastFile.path);
    if ((!makesList && !makesStats) || releases.status(sfv, directory).missing() > 0 || lastFile.slaves.empty()) {
        return;
    }
    std::string group = _master.accounts.user(user).value_or(User()).group;
    std::vector<Entry> files = releases.files(sfv, directory);
    auto create = [&](const std::string &name, const std::string &content) {
        try {
            releases.createFile(joinPath(directory, name), content, user, group, lastFile.slaves[0]);
        } catch (const std::runtime_error &e) {
            logWarn("Unable to create " + name + " in " + directory + ": " + e.what());
        }
    };
    if (makesList) {
        std::string tracks;
        for (const Entry &file : files) {
            tracks += hasExtension(file.name, ".mp3") || hasExtension(file.name, ".flac") ? file.name + "\r\n" : "";
        }
        std::vector<Entry> content = _master.vfs.list(directory);
        bool hasList = std::any_of(content.begin(), content.end(), [](const Entry &entry) {
            return entry.isFile() && (hasExtension(entry.name, ".m3u") || hasExtension(entry.name, ".m3u8"));
        });
        if (!tracks.empty() && !hasList) {
            size_t dot = sfv.fileName.rfind('.');
            create(sfv.fileName.substr(0, dot == 0 ? std::string::npos : dot) + ".m3u", tracks);
        }
    }
    if (makesStats) {
        std::string name = trim(settings->config.get("racestats.file.name", "race-stats.txt"));
        if (isLegalName(name) && !isSfv(name)) {
            create(name, raceFile(directory, files));
        } else {
            logError("Invalid racestats.file.name '" + name + "' in zipscript.conf, no race stats file created");
        }
    }
}

std::string Zipscript::raceFile(const std::string &directory, const std::vector<Entry> &files) const {
    const std::string line = "${number,3}  ${name,-32} ${files,7} ${size,10} ${speed,12} ${share,6}\r\n";
    auto settings = this->settings();
    std::string section = sectionOf(directory);
    std::string text = "Race stats of " + nameOf(directory) + "\r\n";
    auto title = [&](const char *name) {
        text += "\r\n" + fillTemplate(line, {{"number", "#"}, {"name", name}, {"files", "Files"}, {"size", "Size"},
                                             {"speed", "Speed"}, {"share", "Share"}});
    };
    auto add = [&](const std::string &number, const std::string &name, const Racer &racer, const std::string &speed) {
        text += fillTemplate(line, {{"number", number}, {"name", name}, {"files", std::to_string(racer.files)},
                                    {"size", formatBytes(racer.bytes)}, {"speed", speed},
                                    {"share", std::to_string(percentOf(racer.files, int64_t(files.size()))) + "%"}});
    };
    title("Users");
    int number = 1;
    for (const Racer &racer : Releases::users(files)) {
        if (std::optional<User> user = _master.accounts.user(racer.name)) {
            add(std::to_string(number++), settings->names.user(user->name, user->group, section) + "/"
                    + settings->names.groupOf(user->name, user->group, section), racer, speedText(racer));
        }
    }
    title("Groups");
    number = 1;
    for (const Racer &racer : Releases::groups(files)) {
        add(std::to_string(number++), settings->names.group(racer.name, section), racer, speedText(racer));
    }
    Racer all = Releases::sum(files);
    text += "\r\n";
    add("", "Total", all, totalSpeed(all));
    return text;
}

// ---- what a user sees ----

void Zipscript::afterDirectoryChange(Call &call, Reply &reply) {
    if (reply.code != 250) {
        return;
    }
    auto settings = this->settings();
    std::string directory = call.session.directory();
    if (settings->isOn("cwd.racestats.enabled")) {
        addSfvRace(call, directory, reply);
    }
    for (Audio kind : {Audio::Flac, Audio::Mp3}) {
        if (settings->isOn(kind == Audio::Mp3 ? "cwd.mp3info.enabled" : "cwd.flacinfo.enabled")) {
            if (std::optional<AudioInfo> info = releases.audio(kind, directory)) {
                addAudio(call, kind, *info, false, reply);
            }
        }
    }
    try {
        std::optional<Diz> diz = settings->isOn("cwd.diz.info.enabled") ? releases.diz(directory) : std::nullopt;
        if (diz) {
            reply.add(diz->text());
        }
    } catch (const std::runtime_error &e) {
        logDebug("No file_id.diz for " + directory + ": " + e.what());
    }
    if (settings->isOn("cwd.zip.racestats.enabled")) {
        addZipRace(call, directory, reply);
    }
}

void Zipscript::addSfvRace(Call &call, const std::string &directory, Reply &reply) {
    try {
        std::optional<Sfv> sfv = releases.sfv(directory);
        if (sfv && sfv->total() > 0) {
            addRace(call, directory, releases.files(*sfv, directory), releases.status(*sfv, directory), reply);
        }
    } catch (const std::runtime_error &e) {
        logDebug("No race statistics for " + directory + ": " + e.what());
    }
}

void Zipscript::addZipRace(Call &call, const std::string &directory, Reply &reply) {
    try {
        std::optional<Diz> diz = releases.diz(directory);
        if (diz && diz->total > 0) {
            addRace(call, directory, releases.zipFiles(directory), releases.status(*diz, directory), reply);
        }
    } catch (const std::runtime_error &e) {
        logDebug("No race statistics for " + directory + ": " + e.what());
    }
}

void Zipscript::addRace(Call &call, const std::string &directory, const std::vector<Entry> &files,
                        ReleaseStatus status, Reply &reply) {
    auto settings = this->settings();
    auto theme = _master.theme();
    std::string section = sectionOf(directory);
    auto add = [&](const char *key) { reply.add(call.session.text(key)); };
    auto position = [&](int number, const Racer &racer) {
        return Values{{"position", std::to_string(number)}, {"files", std::to_string(racer.files)},
                {"bytes", formatBytes(racer.bytes)}, {"speed", speedText(racer)},
                {"percent", std::to_string(percentOf(racer.files, status.total)) + "%"}};
    };
    add("cwd.racestats.header");
    add("cwd.racers.header");
    int number = 1;
    for (const Racer &racer : Releases::users(files)) {
        if (std::optional<User> user = _master.accounts.user(racer.name)) {
            Values values = position(number++, racer);
            values["user"] = settings->names.user(user->name, user->group, section);
            values["group"] = settings->names.groupOf(user->name, user->group, section);
            reply.add(theme->format("cwd.racers.body", values));
        }
    }
    add("cwd.racers.footer");
    add("cwd.groups.header");
    number = 1;
    for (const Racer &racer : Releases::groups(files)) {
        Values values = position(number++, racer);
        values["group"] = settings->names.group(racer.name, section);
        reply.add(theme->format("cwd.groups.body", values));
    }
    add("cwd.groups.footer");
    Racer all = Releases::sum(files);
    reply.add(call.session.text("cwd.totals.body", {
            {"completefiles", std::to_string(status.present) + "/" + std::to_string(status.total)},
            {"totalbytes", formatBytes(all.bytes)}, {"totalspeed", totalSpeed(all)},
            {"totalpercent", std::to_string(percentOf(status.present, status.total)) + "%"}}));
    add("cwd.racestats.footer");
}

Values Zipscript::audioValues(const AudioInfo &info) {
    auto tag = [&](const std::string &text) { return info.hasTag ? text : "unknown"; };
    int seconds = int(std::clamp(info.seconds, 0.0, 1e9));
    return {{"artist", tag(info.artist)}, {"genre", tag(info.genre)}, {"album", tag(info.album)},
            {"year", tag(info.year)}, {"title", tag(info.title)},
            {"track", tag(info.track == 0 ? "" : std::to_string(info.track))},
            {"bitrate", std::to_string(info.bitrate / 1000) + " kbit/s " + info.encoding},
            {"samplerate", info.sampleRate}, {"stereomode", info.stereoMode},
            {"channels", std::to_string(info.channels)},
            {"runtime", (seconds > 59 ? std::to_string(seconds / 60) + "m " : "") + std::to_string(seconds % 60) + "s"}};
}

void Zipscript::addAudio(Call &call, Audio kind, const AudioInfo &info, bool isUpload, Reply &reply) {
    reply.add(call.session.text(std::string(isUpload ? "stor." : "cwd.")
                                        + (kind == Audio::Mp3 ? "mp3info.text" : "flacinfo.text"),
                                audioValues(info)));
}

std::vector<plugin::File> Zipscript::listing(const std::string &directory) {
    auto settings = this->settings();
    auto theme = _master.theme();
    std::vector<plugin::File> added;
    auto add = [&](const std::string &name, plugin::File::Type type) {
        plugin::File file;
        file.type = type;
        file.name = name;
        file.path = joinPath(directory, name);
        file.owner = file.group = "drftpd";
        file.modified = _master.vfs.get(directory).lastModified;
        added.push_back(std::move(file));
    };
    if (settings->isOn("files.missing.enabled")) {
        try {
            if (std::optional<Sfv> sfv = releases.sfv(directory)) {
                std::vector<Entry> content = _master.vfs.list(directory);
                std::set<std::string, IgnoreCaseLess> present;
                for (const Entry &entry : content) {
                    present.insert(entry.name);
                }
                for (const auto &[name, checksum] : sfv->entries) {
                    if (!present.count(name)) {
                        add(theme->format("zip.files.missing.filename", {{"mfilename", name}}),
                            plugin::File::Regular);
                    }
                }
            }
        } catch (const std::runtime_error &e) {
            logDebug("The missing files of " + directory + " are not known: " + e.what());
        }
    }
    if (settings->isOn("statusbar.enabled")) {
        std::string text = join(statusBar(directory), " " + theme->text("zip.statusbar.separator") + " ");
        if (!text.empty()) {
            add(theme->format("zip.statusbar.format", {{"statusbar", text}}),
                settings->config.isTrue("statusbar.directory", true) ? plugin::File::Directory
                                                                     : plugin::File::Regular);
        }
    }
    return added;
}

std::vector<std::string> Zipscript::statusBar(const std::string &directory) {
    std::vector<std::string> parts;
    auto theme = _master.theme();
    auto attempt = [&](const char *what, const auto &part) {
        try {
            part();
        } catch (const std::runtime_error &e) {
            logDebug(std::string("No ") + what + " in the status bar of " + directory + ": " + e.what());
        }
    };
    auto addStatus = [&](const std::string &prefix, const ReleaseStatus &status, const std::vector<Entry> &files) {
        parts.push_back(theme->format(prefix + "complete", {{"complete.total", std::to_string(status.total)},
                {"complete.number", std::to_string(status.present)},
                {"complete.percent", std::to_string(percentOf(status.present, status.total))},
                {"complete.totalbytes", formatBytes(Releases::sum(files).bytes)}}));
        if (status.offline != 0) {
            parts.push_back(theme->format(prefix + "offline", {{"offline.number", std::to_string(status.offline)},
                    {"offline.percent", std::to_string(percentOf(status.offline, status.present))},
                    {"online.number", std::to_string(status.present)},
                    {"online.percent", std::to_string(percentOf(status.available(), status.present))}}));
        }
    };
    attempt(".sfv", [&] {
        std::optional<Sfv> sfv = releases.sfv(directory);
        if (sfv && sfv->total() != 0) {
            addStatus("zip.statusbar.", releases.status(*sfv, directory), releases.files(*sfv, directory));
        }
    });
    attempt("file_id.diz", [&] {
        std::optional<Diz> diz = releases.diz(directory);
        if (diz && diz->total != 0) {
            addStatus("diz.statusbar.", releases.status(*diz, directory), releases.zipFiles(directory));
        }
    });
    for (Audio kind : {Audio::Flac, Audio::Mp3}) {
        attempt("tag", [&] {
            std::optional<AudioInfo> info = releases.audio(kind, directory);
            if (info && info->hasTag) {
                parts.push_back(theme->format(kind == Audio::Mp3 ? "statusbar.id3tag" : "statusbar.vorbistag",
                        {{"artist", info->artist}, {"genre", info->genre}, {"album", info->album},
                         {"year", info->year}}));
            }
        });
    }
    return parts;
}

} // namespace drftpd
