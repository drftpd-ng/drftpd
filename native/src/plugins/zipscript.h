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
#pragma once

#include "raceannouncer.h"
#include "releases.h"

#include "master.h"

#include <memory>
#include <set>

namespace drftpd {

/** hideuser.*: the names of users and groups as race results show them. */
class RaceNames {
public:
    explicit RaceNames(const Properties &config);

    std::string user(const std::string &user, const std::string &group, const std::string &section) const;
    std::string group(const std::string &group, const std::string &section) const;
    /** The group next to the name of a user. */
    std::string groupOf(const std::string &user, const std::string &group, const std::string &section) const;

private:
    using Names = std::set<std::string, IgnoreCaseLess>;
    static Names names(const std::string &text);
    bool isActive(const std::string &section) const;

    bool _enabled;
    Names _groups, _users, _sections;
    std::string _userPlaceholder, _groupPlaceholder;
};

/**
 * Checks uploads against the .sfv of their directory, zip files and audio, and shows how complete a release is.
 * config/plugins/zipscript.conf
 */
class Zipscript : public plugin::Plugin {
public:
    explicit Zipscript(Master &master) : releases(master), _master(master), _announcer(master) {}

    void load(Host &host) override;
    void reload() override;

    Releases releases;

private:
    struct Settings;
    struct RescanOptions;
    std::shared_ptr<const Settings> settings() const;

    // before commands: a reply denies them
    std::optional<Reply> checkUpload(Call &call);
    std::optional<Reply> checkName(Call &call) const;
    std::optional<Reply> checkDownload(Call &call);
    std::optional<Reply> checkDelete(Call &call);
    bool isDeletable(const User &user, const std::string &path);
    enum class State { Unknown, Incomplete, Complete };
    /** Of the release that the directory belongs to: itself, or one of the two above it. */
    State stateOf(std::string directory);

    // after commands
    void afterDownload(Call &call, Reply &reply);
    void afterUpload(Call &call, Reply &reply);
    void afterDirectoryChange(Call &call, Reply &reply);
    void afterDelete(Call &call);

    /** Nothing: it could not be checked. */
    std::optional<bool> isGoodZip(const Entry &file, Reply &reply);
    void checkAgainstSfv(Call &call, const Entry &file, Reply &reply);
    void checkNewSfv(Call &call, const Entry &file, Reply &reply);
    /** What was uploaded before the .sfv and does not match it. */
    void checkOlderFiles(const Entry &sfvFile, Reply &reply);
    void createReleaseFiles(const Sfv &sfv, const Entry &lastFile, const std::string &user);
    /** For the first file of a release; true when it was deleted. */
    bool deletesByAudioRules(Audio kind, const Entry &file, Reply &reply);

    void addSfvRace(Call &call, const std::string &directory, Reply &reply);
    void addZipRace(Call &call, const std::string &directory, Reply &reply);
    void addRace(Call &call, const std::string &directory, const std::vector<Entry> &files, ReleaseStatus status,
                 Reply &reply);
    void addAudio(Call &call, Audio kind, const AudioInfo &info, bool isUpload, Reply &reply);
    static Values audioValues(const AudioInfo &info);
    /** For IRC: a good file of a release. */
    void announceRace(const Entry &file, const std::string &user, bool isZip);

    std::vector<plugin::File> listing(const std::string &directory);
    std::vector<std::string> statusBar(const std::string &directory);
    std::string raceFile(const std::string &directory, const std::vector<Entry> &files) const;
    std::string sectionOf(const std::string &directory) const;
    void remove(const Entry &file) { _master.files.remove(file); }

    // SITE RESCAN, in rescan.cpp
    Reply rescan(Call &call);
    void rescanDirectory(Call &call, const User &user, const RescanOptions &options, const std::string &directory);
    void rescanFile(Call &call, const User &user, const RescanOptions &options, const Entry &file);
    /** One file that is in the .sfv. */
    void rescanEntry(Call &call, const User &user, const RescanOptions &options, const std::string &name,
                     const std::string &path, int64_t expected, bool isSingle);
    void rescanZips(Call &call, const User &user, const RescanOptions &options, const std::string &directory);
    void makeSfv(Call &call, const User &user, const RescanOptions &options, const std::string &directory);
    int64_t checksumFor(const RescanOptions &options, const Entry &file);

    Master &_master;
    RaceAnnouncer _announcer;
    mutable std::mutex _mutex;
    std::shared_ptr<const Settings> _settings;
};

} // namespace drftpd
