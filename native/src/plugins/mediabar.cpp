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
#include "mediabar.h"

#include "languages.h"
#include "text.h"

namespace drftpd {

namespace {

std::string extensionOf(const std::string &name) {
    size_t dot = name.rfind('.');
    return dot == std::string::npos ? "" : lowerCase(name.substr(dot + 1));
}

/** Shorter, and without anything that a name can not have. */
std::string forBar(const std::string &value) {
    std::string text = replaced(replaced(replaced(value, "pixels", ""), "channels", "ch"), " ", "");
    return replaced(text, "/", "-");
}

std::vector<std::string> languagesOf(const std::vector<MediaInfo::Section> &streams) {
    std::vector<std::string> languages;
    for (const MediaInfo::Section &stream : streams) {
        auto language = stream.find("Language");
        languages.push_back(language == stream.end() ? "" : trim(language->second));
    }
    return languages;
}

} // namespace

void MediaBar::load(Host &host) {
    reload();
    _master.commands.after("STOR", 100, [this](Call &call, Reply &reply) {
        if (reply.code == 226 && call.transfer) {
            afterUpload(call, reply);
        }
    });
    host.addToListings([this](const std::string &path, const std::vector<plugin::File> &) { return listing(path); });
}

void MediaBar::reload() {
    Properties config = Properties::loadConfig("plugins/mediainfo.conf");
    Settings settings;
    for (const std::string &name : split(config.get("sections.exclude", ""), ' ')) {
        settings.excludedSections.insert(trim(name));
    }
    for (const std::string &name : split(config.get("extensions", ""), ' ')) {
        settings.extensions.insert(trim(name));
    }
    settings.extensions.erase("");
    settings.hasBar = config.isTrue("mediabar.enabled", true);
    settings.isDirectory = config.isTrue("mediabar.directory", true);
    settings.nuker = trim(config.get("audio.lang.nuker", "drftpd"));
    for (const std::string &regex : split(config.get("audio.lang.exempt.dirnames.regex", ""), ';')) {
        try {
            if (!trim(regex).empty()) {
                settings.exemptNames.emplace_back(trim(regex));
            }
        } catch (const PatternError &e) {
            logError("mediainfo.conf, audio.lang.exempt.dirnames.regex: " + std::string(e.what()));
        }
    }
    const std::string suffix = ".audio.lang.allowed";
    for (const auto &[key, value] : config.all()) {
        if (key.size() <= suffix.size() || !key.ends_with(suffix)) {
            continue;
        }
        const std::string prefix = key.substr(0, key.size() - std::string("allowed").size());
        LanguageRule rule;
        for (const std::string &language : split(replaced(value, ";", ","), ',')) {
            if (trim(language).empty()) {
                continue;
            }
            rule.allowed.push_back(lowerCase(trim(language)));
            if (!languageCode(language)) {
                logWarn("mediainfo.conf, " + key + ": " + trim(language) + " is no known language, so only the same "
                        "text of mediainfo is allowed");
            }
        }
        rule.nukesUnknown = equalsIgnoreCase(trim(config.get(prefix + "unknown", "allow")), "nuke");
        std::string multiplier = trim(config.get(prefix + "nuke.multiplier", "3"));
        rule.multiplier = 3;
        try {
            rule.multiplier = int(std::clamp<int64_t>(parseLong(multiplier), 0, INT32_MAX));
        } catch (const std::invalid_argument &) {
            logError("mediainfo.conf, " + prefix + "nuke.multiplier is not a number: " + multiplier);
        }
        if (!rule.allowed.empty()) {
            settings.rules[key.substr(0, key.size() - suffix.size())] = std::move(rule);
        }
    }
    std::lock_guard lock(_mutex);
    _settings = std::make_shared<const Settings>(std::move(settings));
}

std::shared_ptr<const MediaBar::Settings> MediaBar::settings() {
    std::lock_guard lock(_mutex);
    return _settings;
}

std::string MediaBar::sectionOf(const std::string &directory) const {
    std::optional<Section> section = _master.sections()->of(directory);
    return section ? section->name : "";
}

std::optional<MediaInfo> MediaBar::infoOf(const Entry &file) {
    try {
        std::optional<MediaInfo> info = _releases.media(file);
        if (info && !info->sampleOk) { // the slave may have deleted it, too
            logInfo("Deleting " + file.path + ", mediainfo says that it is not valid");
            _master.files.remove(file);
        }
        return info;
    } catch (const std::runtime_error &e) { // no slave
        logWarn("mediainfo tells nothing about " + file.path + ": " + e.what());
        return std::nullopt;
    }
}

// ---- after an upload ----

void MediaBar::afterUpload(Call &call, Reply &reply) {
    auto settings = this->settings();
    std::optional<Entry> file = _master.vfs.find(call.transfer->path);
    if (!file || !file->isFile() || file->uploading || file->size == 0
            || !settings->extensions.count(extensionOf(file->name))
            || settings->excludedSections.count(sectionOf(parentOf(file->path)))) {
        return;
    }
    std::optional<MediaInfo> info = infoOf(*file);
    if (info) {
        announce(*file, *info);
    }
    if (info && info->sampleOk) {
        checkLanguage(*settings, *info, parentOf(file->path));
    } else if (info) {
        revokeUpload(_master, *file);
        reply.add("mediainfo: " + file->name + " is not valid, it was deleted");
    }
}

void MediaBar::announce(const Entry &file, const MediaInfo &info) const {
    const std::string directory = parentOf(file.path), extension = extensionOf(file.name);
    Values values{{"dirpath", directory}, {"dirname", nameOf(directory)}, {"filepath", file.path},
            {"filename", file.name}, {"section", sectionOf(directory)}, {"v_Language", "Unknown"},
            {"a_Language", "Unknown"}, {"real_filesize", formatBytes(info.fileSize)},
            {"cal_filesize", formatBytes(info.calculatedSize)}, {"real_format", info.realFormat},
            {"renamed_format", info.uploadedFormat}};
    auto addFirst = [&](const std::string &prefix, const std::vector<MediaInfo::Section> &streams) {
        if (!streams.empty()) {
            for (const auto &[key, value] : streams[0]) {
                values[prefix + key] = replaced(replaced(replaced(value, "pixels", ""), "channels", "ch"), " ", "");
            }
        }
    };
    auto languages = [](const std::vector<MediaInfo::Section> &streams) {
        std::vector<std::string> all = languagesOf(streams);
        std::replace(all.begin(), all.end(), std::string(), std::string("Unknown"));
        return join(all, " | ");
    };
    addFirst("v_", info.video);
    addFirst("a_", info.audio);
    values["a_Languages"] = languages(info.audio);
    values["s_Languages"] = languages(info.subtitles);
    bool isAvi = info.realFormat.empty() ? extension == "avi" : info.realFormat == "AVI"; // these can not be checked
    std::string result = !info.sampleOk ? info.calculatedSize == 0 ? "unreadable" : "nok" : isAvi ? "" : "ok";
    std::vector<std::string> kinds{""};
    for (const auto &[kind, streams] : {std::pair(".video", &info.video), std::pair(".audio", &info.audio),
                                        std::pair(".sub", &info.subtitles)}) {
        if (!streams->empty()) {
            kinds.push_back(kind);
        }
    }
    _master.announce("mediainfo", directory, [=, isRenamed = !info.realFormat.empty()](Announcer &to) {
        Values all = values;
        all["sample_ok"] = (result.empty() ? "" : to.format("mediainfo." + result, values))
                + (isRenamed ? " " + to.format("mediainfo.type.missmatch", values) : "");
        for (const std::string &kind : kinds) {
            if (std::string key = "mediainfo." + extension + kind; kind.empty() || to.hasText(key)) {
                to.say(key, all);
            }
        }
    });
}

bool MediaBar::LanguageRule::allows(const std::string &language) const {
    std::optional<std::string> code = languageCode(language);
    return std::any_of(allowed.begin(), allowed.end(), [&](const std::string &one) {
        return one == lowerCase(language) || (code && code == languageCode(one));
    });
}

bool MediaBar::LanguageRule::isBroken(const std::vector<std::string> &languages) const {
    bool isUnknown = languages.empty();
    for (const std::string &language : languages) {
        if (!language.empty() && allows(language)) {
            return false;
        }
        isUnknown |= language.empty();
    }
    return !isUnknown || nukesUnknown;
}

void MediaBar::checkLanguage(const Settings &settings, const MediaInfo &info, const std::string &directory) {
    auto rule = settings.rules.find(sectionOf(directory));
    std::vector<std::string> languages = languagesOf(info.audio);
    if (rule == settings.rules.end() || !rule->second.isBroken(languages)) {
        return;
    }
    std::string release = equalsIgnoreCase(nameOf(directory), "sample") ? parentOf(directory) : directory;
    std::string name = nameOf(release);
    if (release == "/" || name.starts_with(Nukes::PREFIX) || _master.nukes.isApproved(release)
            || std::any_of(settings.exemptNames.begin(), settings.exemptNames.end(),
                           [&](const Pattern &pattern) { return pattern.matches(name); })) {
        return;
    }
    if (!_master.accounts.user(settings.nuker)) {
        logError("Can not nuke " + release + " for its language, there is no user " + settings.nuker);
        return;
    }
    for (std::string &language : languages) {
        language = language.empty() ? "unknown" : language;
    }
    try {
        _master.nukes.nuke(release, rule->second.multiplier, "Audio language not allowed (found: ["
                + join(languages, ", ") + "], allowed: [" + join(rule->second.allowed, ", ") + "])", settings.nuker);
    } catch (const std::exception &e) {
        logError("Can not nuke " + release + " for its language: " + e.what());
    }
}

// ---- in listings ----

std::vector<plugin::File> MediaBar::listing(const std::string &directory) {
    auto settings = this->settings();
    std::vector<plugin::File> bars;
    if (!settings->hasBar || settings->extensions.empty() || directory == "/"
            || settings->excludedSections.count(sectionOf(directory))) {
        return bars;
    }
    for (const Entry &file : _master.vfs.list(directory)) {
        if (!file.isFile() || file.uploading || file.size == 0 || !settings->extensions.count(extensionOf(file.name))) {
            continue;
        }
        for (const std::string &text : barsOf(file)) {
            plugin::File bar;
            bar.type = settings->isDirectory ? plugin::File::Directory : plugin::File::Regular;
            bar.name = text;
            bar.path = joinPath(directory, text);
            bar.owner = bar.group = "drftpd";
            bar.modified = _master.vfs.get(directory).lastModified;
            bars.push_back(std::move(bar));
        }
    }
    return bars;
}

std::vector<std::string> MediaBar::barsOf(const Entry &file) {
    std::optional<MediaInfo> info = infoOf(file);
    std::vector<std::string> bars;
    if (!info || !info->sampleOk) {
        return bars;
    }
    Values values{{"v_Language", "Unknown"}, {"a_Language", "Unknown"}};
    for (const auto &[prefix, streams] : {std::pair("v_", &info->video), {"a_", &info->audio}}) {
        for (const MediaInfo::Section &stream : *streams) {
            for (const auto &[key, value] : stream) {
                values[prefix + key] = forBar(value);
            }
        }
    }
    std::vector<std::string> subtitles = languagesOf(info->subtitles);
    for (std::string &language : subtitles) {
        language = language.empty() ? "Unknown" : forBar(language);
    }
    values["s_Languages"] = join(subtitles, "_");
    auto theme = _master.theme();
    auto add = [&](const std::string &kind, bool hasStreams) {
        std::string bar = hasStreams ? trim(theme->format(extensionOf(file.name) + "bar." + kind, values)) : "";
        if (!bar.empty()) {
            bars.push_back(bar);
        }
    };
    add("video", !info->video.empty());
    add("audio", !info->audio.empty());
    add("sub", !subtitles.empty());
    return bars;
}

} // namespace drftpd
