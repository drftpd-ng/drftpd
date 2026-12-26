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

#include "releases.h"

#include "master.h"

#include <algorithm>
#include <bit>
#include <cmath>
#include <cstring>

namespace drftpd {

namespace {

/** Where 5.0 keeps something: the class of the value, which is also its owner, and the key. */
struct Place {
    const char *type, *key;
};
constexpr Place SFV{"org.drftpd.zipscript.common.sfv.SFVInfo", "sfv"};
constexpr Place DIZ{"org.drftpd.zipscript.common.zip.DizInfo", "diz"};
constexpr Place MP3{"org.drftpd.zipscript.common.mp3.MP3Info", "mp3"};
constexpr Place MEDIA{"org.drftpd.mediainfo.common.MediaInfo", "mediainfo"};
constexpr Place FLAC{"org.drftpd.zipscript.common.flac.FlacInfo", "flac"};

const Place &placeOf(Audio kind) {
    return kind == Audio::Mp3 ? MP3 : FLAC;
}

const char *extensionOf(Audio kind) {
    return kind == Audio::Mp3 ? ".mp3" : ".flac";
}

std::string genreName(int number) {
    static const char *const GENRES[] = {
#include "id3genres.inc"
    };
    return number >= 0 && number < int(std::size(GENRES)) ? GENRES[number] : "";
}

// ---- the answers of slaves ----

java::ValuePtr objectIn(const java::ValuePtr &value, const char *field) {
    if (!value || !value->fields.count(field)) {
        return nullptr;
    }
    return value->fields.at(field);
}

std::string textIn(const java::ValuePtr &value, const char *field) {
    java::ValuePtr text = objectIn(value, field);
    return text && text->kind == java::Value::String ? text->text : "";
}

int64_t numberIn(const java::ValuePtr &value, const char *field) {
    auto it = value->numbers.find(field);
    return it == value->numbers.end() ? 0 : it->second;
}

double floatIn(const java::ValuePtr &value, const char *field) {
    return double(std::bit_cast<float>(uint32_t(numberIn(value, field))));
}

Sfv sfvOf(const java::ValuePtr &answer) {
    java::ValuePtr info = objectIn(answer, "_sfv");
    java::ValuePtr map = objectIn(info, "_entries");
    if (!map) {
        throw SlaveFailure(SlaveFailure::Failed, "The slave sent no content of the .sfv");
    }
    Sfv sfv;
    sfv.checksum = numberIn(info, "_checksum");
    for (size_t i = 0; i + 1 < map->items.size(); i += 2) { // names and numbers in turn
        if (map->items[i] && map->items[i + 1]) {
            sfv.entries[map->items[i]->text] = numberIn(map->items[i + 1], "value");
        }
    }
    return sfv;
}

std::optional<AudioInfo> audioOf(Audio kind, const java::ValuePtr &answer) {
    java::ValuePtr value = objectIn(answer, kind == Audio::Mp3 ? "_mp3info" : "_flacinfo");
    if (!value) {
        return std::nullopt;
    }
    AudioInfo info;
    java::ValuePtr tag = objectIn(value, kind == Audio::Mp3 ? "_id3tag" : "_vorbisTag");
    if (tag) {
        info.hasTag = true;
        info.artist = textIn(tag, "_artist");
        info.album = textIn(tag, "_album");
        info.title = textIn(tag, "_title");
        info.year = textIn(tag, "_year");
        info.comment = textIn(tag, "_comment");
        info.track = int(numberIn(tag, "_track"));
        if (kind == Audio::Mp3) {
            info.track &= 0xFF;
            info.genreNumber = int(numberIn(tag, "_genre") & 0xFF);
        }
        info.genre = kind == Audio::Mp3 ? genreName(info.genreNumber) : textIn(tag, "_genre");
    }
    if (kind == Audio::Mp3) {
        info.seconds = floatIn(value, "_runtime") / 1000;
        info.bitrate = int(numberIn(value, "_bitrate"));
        info.encoding = textIn(value, "_encodingtype");
        info.sampleRate = textIn(value, "_samplerate");
        info.stereoMode = textIn(value, "_stereoMode");
    } else {
        info.seconds = floatIn(value, "_runtime");
        info.sampleRate = std::to_string(numberIn(value, "_samplerate"));
        info.channels = int(numberIn(value, "_channels"));
    }
    return info;
}

// ---- the files of 5.0 ----

Json real(double number) {
    return Json::parse(formatFloat(std::isfinite(number) ? float(number) : 0));
}

Json toJson(const Sfv &sfv) {
    Json entries = Json::object("org.drftpd.common.vfs.CaseInsensitiveTreeMap");
    for (const auto &[name, checksum] : sfv.entries) {
        entries.members().emplace_back(name, checksum);
    }
    Json json = Json::object(SFV.type);
    json.set("_entries", std::move(entries));
    json.set("_sfvFileName", sfv.fileName);
    json.set("_checksum", sfv.checksum);
    return json;
}

Sfv sfvOf(const Json &json) {
    Sfv sfv;
    sfv.fileName = json.string("_sfvFileName");
    sfv.checksum = json.at("_checksum").number();
    const std::vector<Json::Member> &entries = json.at("_entries").members();
    for (size_t i = 0; i < entries.size(); i++) {
        if (i > 0 || entries[i].first != "@type") {
            sfv.entries[entries[i].first] = entries[i].second.number();
        }
    }
    return sfv;
}

Json toJson(const Diz &diz) {
    Json json = Json::object(DIZ.type);
    json.set("_dizValid", true);
    json.set("_dizTotal", int64_t(diz.total));
    json.set("_dizString", diz.encoded);
    return json;
}

Json toJson(Audio kind, const AudioInfo &info) {
    bool isMp3 = kind == Audio::Mp3;
    Json json = Json::object(placeOf(kind).type), tag;
    if (info.hasTag) {
        tag = Json::object(isMp3 ? "org.drftpd.zipscript.common.mp3.ID3Tag"
                                 : "org.drftpd.zipscript.common.flac.VorbisTag");
        if (isMp3) { // the numbers are signed bytes there
            tag.set("_genre", int64_t(int8_t(info.genreNumber)));
            tag.set("_track", int64_t(int8_t(info.track)));
            tag.set("_comment", info.comment);
        } else {
            tag.set("_genre", info.genre);
            tag.set("_track", int64_t(info.track));
        }
        tag.set("_artist", info.artist);
        tag.set("_album", info.album);
        tag.set("_title", info.title);
        tag.set("_year", info.year);
    }
    json.set(isMp3 ? "_id3tag" : "_vorbisTag", std::move(tag));
    if (isMp3) {
        json.set("_bitrate", int64_t(info.bitrate));
        json.set("_samplerate", info.sampleRate);
        json.set("_encodingtype", info.encoding);
        json.set("_stereoMode", info.stereoMode);
        json.set("_runtime", real(info.seconds * 1000));
    } else {
        json.set("_samplerate", Json::parse(info.sampleRate));
        json.set("_channels", int64_t(info.channels));
        json.set("_runtime", real(info.seconds));
    }
    return json;
}

AudioInfo audioOf(Audio kind, const Json &json) {
    bool isMp3 = kind == Audio::Mp3;
    AudioInfo info;
    const Json &tag = json.at(isMp3 ? "_id3tag" : "_vorbisTag");
    info.hasTag = !tag.isNull();
    info.artist = tag.string("_artist");
    info.album = tag.string("_album");
    info.title = tag.string("_title");
    info.year = tag.string("_year");
    info.comment = tag.string("_comment");
    info.track = int(tag.at("_track").number());
    if (isMp3) {
        info.track &= 0xFF;
        info.genreNumber = int(tag.at("_genre").number(-1) & 0xFF);
    }
    info.genre = isMp3 ? genreName(info.genreNumber) : tag.string("_genre");
    info.seconds = json.at("_runtime").real() / (isMp3 ? 1000 : 1);
    info.bitrate = int(json.at("_bitrate").number());
    info.encoding = json.string("_encodingtype");
    info.sampleRate = json.at("_samplerate").text();
    info.stereoMode = json.string("_stereoMode");
    info.channels = int(json.at("_channels").number());
    return info;
}

std::vector<MediaInfo::Section> sectionsIn(const java::ValuePtr &info, const char *field) {
    std::vector<MediaInfo::Section> sections;
    java::ValuePtr list = objectIn(info, field);
    for (const java::ValuePtr &map : list ? list->items : std::vector<java::ValuePtr>()) {
        MediaInfo::Section &section = sections.emplace_back();
        for (size_t i = 0; map && i + 1 < map->items.size(); i += 2) { // names and values in turn
            if (map->items[i] && map->items[i + 1]) {
                section[map->items[i]->text] = map->items[i + 1]->text;
            }
        }
    }
    return sections;
}

std::optional<MediaInfo> mediaOf(const java::ValuePtr &answer) {
    java::ValuePtr value = objectIn(answer, "_mediaInfo");
    if (!value) {
        return std::nullopt;
    }
    MediaInfo info;
    info.sampleOk = numberIn(value, "_sampleOk") != 0;
    info.fileSize = numberIn(value, "_actFileSize");
    info.calculatedSize = numberIn(value, "_calFileSize");
    info.realFormat = textIn(value, "_realFormat");
    info.uploadedFormat = textIn(value, "_uploadedFormat");
    info.video = sectionsIn(value, "_videoInfos");
    info.audio = sectionsIn(value, "_audioInfos");
    info.subtitles = sectionsIn(value, "_subInfos");
    return info;
}

Json toJson(const std::vector<MediaInfo::Section> &sections) {
    std::vector<Json> items;
    for (const MediaInfo::Section &section : sections) {
        Json map = Json::object("java.util.HashMap");
        for (const auto &[key, value] : section) {
            if (!key.starts_with("@")) { // for the reader these are not names
                map.members().emplace_back(key, value);
            }
        }
        items.push_back(std::move(map));
    }
    return Json::collection("java.util.ArrayList", std::move(items));
}

/** The general information is not kept: nothing uses it, and it has the path on the slave. */
Json toJson(const MediaInfo &info, const Entry &file) {
    Json json = Json::object(MEDIA.type);
    json.set("_fileName", file.name);
    json.set("_checksum", file.checksum);
    json.set("_sampleOk", info.sampleOk);
    json.set("_actFileSize", info.fileSize);
    json.set("_calFileSize", info.calculatedSize);
    json.set("_realFormat", info.realFormat);
    json.set("_uploadedFormat", info.uploadedFormat);
    json.set("_generalInfo", Json());
    json.set("_videoInfos", toJson(info.video));
    json.set("_audioInfos", toJson(info.audio));
    json.set("_subInfos", toJson(info.subtitles));
    return json;
}

MediaInfo mediaOf(const Json &json) {
    auto sections = [&](const char *field) {
        std::vector<MediaInfo::Section> sections;
        for (const Json &map : json.at(field).items()) {
            MediaInfo::Section &section = sections.emplace_back();
            for (const auto &[key, value] : map.members()) {
                if (!key.starts_with("@")) {
                    section[key] = value.text();
                }
            }
        }
        return sections;
    };
    MediaInfo info;
    info.sampleOk = json.at("_sampleOk").isTrue();
    info.fileSize = json.at("_actFileSize").number();
    info.calculatedSize = json.at("_calFileSize").number();
    info.realFormat = json.string("_realFormat");
    info.uploadedFormat = json.string("_uploadedFormat");
    info.video = sections("_videoInfos");
    info.audio = sections("_audioInfos");
    info.subtitles = sections("_subInfos");
    return info;
}

std::vector<Racer> rank(const std::vector<Entry> &files, std::string Entry::*name) {
    std::vector<Racer> racers;
    for (const Entry &file : files) {
        auto racer = std::find_if(racers.begin(), racers.end(), [&](const Racer &r) { return r.name == file.*name; });
        if (racer == racers.end()) {
            racer = racers.insert(racer, {file.*name});
        }
        racer->files++;
        racer->bytes += file.size;
        racer->millis += file.transferTime;
    }
    std::stable_sort(racers.begin(), racers.end(), [](const Racer &a, const Racer &b) { return a.bytes > b.bytes; });
    return racers;
}

} // namespace

std::string Diz::text() const {
    static const std::string DIGITS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string bytes;
    uint32_t bits = 0;
    int count = 0;
    for (char c : encoded) {
        size_t digit = DIGITS.find(c);
        if (digit == std::string::npos) {
            continue; // the end of a line, or of the text
        }
        bits = bits << 6 | uint32_t(digit);
        count += 6;
        if (count >= 8) {
            count -= 8;
            bytes += char(bits >> count);
        }
    }
    return fromLatin1(bytes);
}

int percentOf(int64_t part, int64_t total) {
    return total <= 0 ? 0 : int(part * 100 / total);
}

bool hasExtension(const std::string &name, const char *extension) {
    size_t length = strlen(extension);
    return name.size() >= length && equalsIgnoreCase(std::string_view(name).substr(name.size() - length), extension);
}

// ---- asking slaves ----

java::ValuePtr Releases::ask(const Entry &file, const std::string &command, std::vector<std::string> more) {
    more.insert(more.begin(), file.path);
    std::vector<SlavePtr> slaves = _master.slaves.available(file.slaves);
    for (size_t i = 0; i < slaves.size(); i++) {
        try {
            return slaves[i]->request(command, more);
        } catch (const std::runtime_error &e) {
            if (i + 1 == slaves.size()) {
                throw;
            }
            logDebug("Asking another slave for " + command + " of " + file.path + ": " + e.what());
        }
    }
    throw SlaveUnavailable("No slave has " + file.path + " available");
}

int64_t Releases::checksum(const Entry &file) {
    if (file.checksum != 0 || file.size == 0) {
        return file.checksum;
    }
    {
        std::unique_lock lock(_mutex);
        if (_checking.count(file.path)) {
            _checked.wait(lock, [&] { return !_checking.count(file.path); });
            lock.unlock();
            std::optional<Entry> now = _master.vfs.find(file.path);
            return now ? now->checksum : 0;
        }
        _checking.insert(file.path);
    }
    struct Done {
        Releases &all;
        const std::string &path;
        ~Done() {
            std::lock_guard lock(all._mutex);
            all._checking.erase(path);
            all._checked.notify_all();
        }
    } done{*this, file.path};
    int64_t checksum = numberIn(ask(file, "checksum"), "_checksum");
    _master.vfs.setChecksum(file.path, checksum);
    return checksum;
}

std::vector<Entry> Releases::finished(const std::string &directory, const char *extension) {
    std::vector<Entry> files = _master.vfs.list(directory);
    std::erase_if(files, [&](const Entry &file) {
        return !file.isFile() || file.uploading || file.size == 0 || !hasExtension(file.name, extension);
    });
    return files;
}

size_t Releases::stateOf(const std::vector<Entry> &files) {
    std::string state;
    for (const Entry &file : files) {
        state += file.name + '/' + std::to_string(file.size) + '/' + std::to_string(file.lastModified) + '/';
    }
    return std::hash<std::string>()(state);
}

bool Releases::isKnownEmpty(const std::string &key, const std::vector<Entry> &files) {
    if (files.empty()) {
        return true;
    }
    std::lock_guard lock(_mutex);
    auto it = _empty.find(key);
    return it != _empty.end() && it->second == stateOf(files);
}

void Releases::setKnownEmpty(const std::string &key, const std::vector<Entry> &files) {
    std::lock_guard lock(_mutex);
    if (_empty.size() >= 10000) {
        _empty.clear();
    }
    _empty[key] = stateOf(files);
}

// ---- .sfv ----

std::optional<Sfv> Releases::sfv(const std::string &directory) {
    if (std::optional<Json> json = _master.vfs.metadata(directory, SFV.type, SFV.key)) {
        Sfv known = sfvOf(*json);
        std::optional<Entry> file = known.fileName.empty() ? std::nullopt
                : _master.vfs.find(joinPath(directory, known.fileName));
        if (file && file->isFile()) {
            try {
                if (checksum(*file) == known.checksum) {
                    return known;
                }
            } catch (const std::runtime_error &) { // nobody knows better
                return known;
            }
        }
        logInfo("The .sfv of " + directory + " has changed");
        forgetSfv(directory);
    }
    std::vector<Entry> files = finished(directory, ".sfv");
    if (files.empty()) {
        return std::nullopt;
    }
    Sfv sfv = sfvOf(ask(files[0], "sfvFile"));
    sfv.fileName = files[0].name;
    if (_lowercaseSfv) {
        decltype(sfv.entries) entries;
        for (const auto &[name, crc] : sfv.entries) {
            entries[lowerCase(name)] = crc;
        }
        sfv.entries = std::move(entries);
    }
    _master.vfs.setMetadata(directory, SFV.type, SFV.key, toJson(sfv));
    return sfv;
}

ReleaseStatus Releases::status(const Sfv &sfv, const std::string &directory) {
    ReleaseStatus status{sfv.total()};
    for (const Entry &file : _master.vfs.list(directory)) {
        auto entry = file.isFile() ? sfv.entries.find(file.name) : sfv.entries.end();
        if (entry == sfv.entries.end() || file.uploading) {
            continue;
        }
        try {
            status.present += checksum(file) == entry->second;
        } catch (const std::runtime_error &e) {
            logDebug("No checksum of " + file.path + ": " + e.what());
        }
        status.offline += _master.slaves.available(file.slaves).empty();
    }
    return status;
}

std::vector<Entry> Releases::files(const Sfv &sfv, const std::string &directory) {
    std::vector<Entry> files = _master.vfs.list(directory);
    std::erase_if(files, [&](const Entry &file) { return !file.isFile() || !sfv.entries.count(file.name); });
    std::sort(files.begin(), files.end(),
              [](const Entry &a, const Entry &b) { return compareIgnoreCase(a.name, b.name) < 0; });
    return files;
}

std::string Releases::problemOfSfv(const Entry &file) {
    const std::string prefix = "Invalid SFV: ";
    try {
        ask(file, "sfvFile", {"strict"});
        return "";
    } catch (const SlaveFailure &e) {
        std::string message = e.what();
        if (message.rfind(prefix, 0) != 0) {
            throw;
        }
        return message.substr(prefix.size());
    }
}

bool Releases::createFile(const std::string &path, const std::string &content, const std::string &user,
                          const std::string &group, const std::string &slaveName) {
    if (_master.vfs.find(path)) {
        return false;
    }
    SlavePtr slave = _master.slaves.find(slaveName);
    if (!slave || !slave->isAvailable()) {
        throw SlaveUnavailable("The slave " + slaveName + " is offline");
    }
    int64_t checksum = sfvOf(slave->request("writeSfv", {path, content})).checksum;
    try {
        _master.vfs.createFile(path, user, group, slaveName, int64_t(content.size()));
        _master.vfs.setChecksum(path, checksum);
    } catch (const VfsError &e) {
        if (e.kind == VfsError::Exists) {
            return false;
        }
        _master.slaves.deleteFile(path, {slaveName});
        throw;
    }
    return true;
}

std::optional<ReleaseStatus> Releases::knownStatus(const std::string &directory) {
    ReleaseStatus status;
    std::function<bool(const std::string &)> isPart;
    if (std::optional<Json> json = _master.vfs.metadata(directory, SFV.type, SFV.key)) {
        Sfv sfv = sfvOf(*json);
        status.total = sfv.total();
        isPart = [sfv](const std::string &name) { return sfv.entries.count(name) != 0; };
    } else if ((json = _master.vfs.metadata(directory, DIZ.type, DIZ.key))) {
        status.total = int(json->at("_dizTotal").number());
        isPart = [](const std::string &name) { return hasExtension(name, ".zip"); };
    } else {
        return std::nullopt;
    }
    for (const Entry &file : _master.vfs.list(directory)) {
        if (file.isFile() && isPart(file.name)) {
            status.present += !file.uploading;
            status.offline += _master.slaves.available(file.slaves).empty();
        }
    }
    return status;
}

void Releases::forgetSfv(const std::string &directory) {
    _master.vfs.setMetadata(directory, SFV.type, SFV.key, std::nullopt);
}

// ---- zip files ----

std::optional<Diz> Releases::readDiz(const std::string &directory) {
    std::vector<Entry> files = finished(directory, ".zip");
    if (isKnownEmpty("diz " + directory, files)) {
        return std::nullopt;
    }
    std::exception_ptr failure;
    for (const Entry &file : files) {
        try {
            java::ValuePtr info = objectIn(ask(file, "zipDiz"), "_dizInfo");
            if (info && numberIn(info, "_dizValid")) {
                return Diz{int(numberIn(info, "_dizTotal")), textIn(info, "_dizString")};
            }
        } catch (const std::runtime_error &e) {
            logDebug("No file_id.diz of " + file.path + ": " + e.what());
            failure = std::current_exception();
        }
    }
    if (failure) {
        std::rethrow_exception(failure);
    }
    setKnownEmpty("diz " + directory, files);
    return std::nullopt;
}

std::optional<Diz> Releases::diz(const std::string &directory) {
    if (std::optional<Json> json = _master.vfs.metadata(directory, DIZ.type, DIZ.key)) {
        return Diz{int(json->at("_dizTotal").number()), json->string("_dizString")};
    }
    std::optional<Diz> diz = readDiz(directory);
    if (diz) {
        _master.vfs.setMetadata(directory, DIZ.type, DIZ.key, toJson(*diz));
    }
    return diz;
}

std::optional<Diz> Releases::refreshDiz(const std::string &directory) {
    {
        std::lock_guard lock(_mutex);
        _empty.erase("diz " + directory);
    }
    std::optional<Diz> diz = readDiz(directory);
    _master.vfs.setMetadata(directory, DIZ.type, DIZ.key, diz ? std::optional(toJson(*diz)) : std::nullopt);
    return diz;
}

ReleaseStatus Releases::status(const Diz &diz, const std::string &directory) {
    ReleaseStatus status{diz.total};
    for (const Entry &file : zipFiles(directory)) {
        status.present += !file.uploading;
        status.offline += !file.uploading && _master.slaves.available(file.slaves).empty();
    }
    return status;
}

std::vector<Entry> Releases::zipFiles(const std::string &directory) {
    std::vector<Entry> files = _master.vfs.list(directory);
    std::erase_if(files, [](const Entry &file) { return !file.isFile() || !hasExtension(file.name, ".zip"); });
    return files;
}

bool Releases::isIntactZip(const Entry &file) {
    return numberIn(ask(file, "zipCRC"), "_integrityOk") != 0;
}

void Releases::forgetDiz(const std::string &directory) {
    _master.vfs.setMetadata(directory, DIZ.type, DIZ.key, std::nullopt);
}

// ---- audio ----

std::optional<AudioInfo> Releases::knownAudio(Audio kind, const std::string &path) {
    std::optional<Json> json = _master.vfs.metadata(path, placeOf(kind).type, placeOf(kind).key);
    return json ? std::optional(audioOf(kind, *json)) : std::nullopt;
}

std::optional<AudioInfo> Releases::readAudio(Audio kind, const Entry &file) {
    std::optional<AudioInfo> info = audioOf(kind, ask(file, kind == Audio::Mp3 ? "mP3File" : "flacFile"));
    if (info && info->isUseful()) {
        std::string directory = parentOf(file.path);
        std::optional<AudioInfo> ofAll = knownAudio(kind, directory);
        for (const std::string &path : {file.path, directory}) {
            if (path == file.path || !ofAll || !ofAll->isUseful()) {
                _master.vfs.setMetadata(path, placeOf(kind).type, placeOf(kind).key, toJson(kind, *info));
            }
        }
    }
    return info;
}

std::optional<AudioInfo> Releases::audio(Audio kind, const std::string &directory) {
    std::optional<AudioInfo> known = knownAudio(kind, directory);
    if (known && known->isUseful()) {
        return known;
    }
    std::vector<Entry> files = finished(directory, extensionOf(kind));
    std::string key = placeOf(kind).key + (" " + directory);
    if (isKnownEmpty(key, files)) {
        return known;
    }
    bool isComplete = true;
    for (const Entry &file : files) {
        try {
            std::optional<AudioInfo> info = knownAudio(kind, file.path);
            info = info ? info : readAudio(kind, file);
            known = info ? info : known;
        } catch (const std::runtime_error &e) {
            logDebug("No audio information of " + file.path + ": " + e.what());
            isComplete = false;
        }
        if (known && known->isUseful()) {
            break;
        }
    }
    if (known) {
        _master.vfs.setMetadata(directory, placeOf(kind).type, placeOf(kind).key, toJson(kind, *known));
    }
    if (isComplete && !(known && known->isUseful())) {
        setKnownEmpty(key, files);
    }
    return known;
}

std::optional<AudioInfo> Releases::audio(Audio kind, const Entry &file) {
    std::optional<AudioInfo> known = knownAudio(kind, file.path);
    return known ? known : file.size > 0 ? readAudio(kind, file) : std::nullopt;
}

void Releases::forgetAudio(Audio kind, const std::string &directory) {
    _master.vfs.setMetadata(directory, placeOf(kind).type, placeOf(kind).key, std::nullopt);
}

// ---- videos ----

std::optional<MediaInfo> Releases::knownMedia(const Entry &file) {
    std::optional<Json> json = _master.vfs.metadata(file.path, MEDIA.type, MEDIA.key);
    bool isSame = json && json->at("_checksum").number() == file.checksum;
    return isSame ? std::optional(mediaOf(*json)) : std::nullopt;
}

std::optional<MediaInfo> Releases::media(const Entry &file) {
    std::optional<MediaInfo> info = knownMedia(file);
    if (info || isKnownEmpty("media " + file.path, {file})) {
        return info;
    }
    info = mediaOf(ask(file, "mediaInfo"));
    if (!info) {
        setKnownEmpty("media " + file.path, {file});
    } else if (info->sampleOk) {
        _master.vfs.setMetadata(file.path, MEDIA.type, MEDIA.key, toJson(*info, file));
    }
    return info;
}

// ---- who uploaded it ----

std::vector<Racer> Releases::users(const std::vector<Entry> &files) {
    return rank(files, &Entry::user);
}

std::vector<Racer> Releases::groups(const std::vector<Entry> &files) {
    return rank(files, &Entry::group);
}

Racer Releases::sum(const std::vector<Entry> &files) {
    Racer all;
    for (const Entry &file : files) {
        all.files++;
        all.bytes += file.size;
        all.millis += file.transferTime;
    }
    return all;
}

} // namespace drftpd
