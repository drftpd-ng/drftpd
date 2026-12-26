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

#include "files.h"
#include "media.h"
#include "slaves.h"

#include <condition_variable>
#include <mutex>
#include <optional>
#include <set>
#include <string>
#include <unordered_map>
#include <vector>

/** What the files of a release tell about it: its .sfv, the file_id.diz of its zip files and the tags of its audio. */
namespace drftpd {

class Master;

struct Sfv {
    std::string fileName;
    int64_t checksum = 0; // of the .sfv itself
    std::map<std::string, int64_t, IgnoreCaseLess> entries;

    int total() const { return int(entries.size()); }
};

struct Diz {
    int total = 0;
    std::string encoded; // base64 of ISO-8859-1

    std::string text() const;
};

struct ReleaseStatus {
    int total = 0, present = 0, offline = 0;

    int missing() const { return total - present; }
    int available() const { return present - offline; }
};

enum class Audio { Mp3, Flac };

struct AudioInfo {
    bool hasTag = false;
    std::string artist, album, title, year, genre, comment;
    int genreNumber = -1; // Mp3
    int track = 0;

    double seconds = 0;
    int bitrate = 0; // Mp3, in bits per second
    std::string encoding, sampleRate, stereoMode;
    int channels = 0; // Flac

    bool isUseful() const { return hasTag && !genre.empty() && !year.empty(); }
};

/** Files that belong to one user or one group. */
struct Racer {
    std::string name;
    int files = 0;
    int64_t bytes = 0, millis = 0;

    int64_t speed() const { return millis == 0 ? 0 : int64_t(double(bytes) / (double(millis) / 1000.0)); }
};

int percentOf(int64_t part, int64_t total);
bool hasExtension(const std::string &name, const char *extension); // ".sfv", in any case

/**
 * Asks the slaves, and keeps the answers with the directories and files, where 5.0 keeps them. All functions throw
 * VfsError when the directory is gone, and SlaveUnavailable or SlaveFailure when no slave could answer.
 */
class Releases {
public:
    explicit Releases(Master &master) : _master(master) {}

    /** From the configuration: names of files in lower case. */
    void setLowercaseSfv(bool on) { _lowercaseSfv = on; }

    std::optional<Sfv> sfv(const std::string &directory);
    ReleaseStatus status(const Sfv &sfv, const std::string &directory);
    /** The files of the .sfv that are there, in its order. */
    std::vector<Entry> files(const Sfv &sfv, const std::string &directory);
    /** What is wrong with it for sfv.strict; empty when it is valid. */
    std::string problemOfSfv(const Entry &file);
    /** Writes a small file to the slave and adds it to the directory. False when there is one with that name. */
    bool createFile(const std::string &path, const std::string &content, const std::string &user,
                    const std::string &group, const std::string &slave);

    std::optional<Diz> diz(const std::string &directory);
    ReleaseStatus status(const Diz &diz, const std::string &directory);
    std::vector<Entry> zipFiles(const std::string &directory);
    bool isIntactZip(const Entry &file);
    /** Reads it again. Nothing when no zip file has a usable one. */
    std::optional<Diz> refreshDiz(const std::string &directory);

    /** Of the first file with a useful tag, or else of any. */
    std::optional<AudioInfo> audio(Audio kind, const std::string &directory);
    std::optional<AudioInfo> audio(Audio kind, const Entry &file);

    /** What mediainfo tells about a video. Kept, unless it says that the file is not valid. */
    std::optional<MediaInfo> media(const Entry &file);
    std::optional<MediaInfo> knownMedia(const Entry &file);

    /** The known one, or else from a slave; 0 for an empty file. */
    int64_t checksum(const Entry &file);

    // What is kept with the directory, without asking a slave or a look at whether it is still right
    std::optional<ReleaseStatus> knownStatus(const std::string &directory);
    std::optional<AudioInfo> knownAudio(Audio kind, const std::string &path);

    void forgetSfv(const std::string &directory);
    void forgetDiz(const std::string &directory);
    void forgetAudio(Audio kind, const std::string &directory);

    static std::vector<Racer> users(const std::vector<Entry> &files); // the most bytes first
    static std::vector<Racer> groups(const std::vector<Entry> &files);
    static Racer sum(const std::vector<Entry> &files);

    /** The answer of one of the slaves that have the file; throws SlaveUnavailable or SlaveFailure. */
    java::ValuePtr ask(const Entry &file, const std::string &command, std::vector<std::string> more = {});

private:
    std::vector<Entry> finished(const std::string &directory, const char *extension);
    std::optional<Diz> readDiz(const std::string &directory);
    std::optional<AudioInfo> readAudio(Audio kind, const Entry &file);

    /** Whether these files had nothing to tell the last time, so that a listing does not ask for it again. */
    bool isKnownEmpty(const std::string &key, const std::vector<Entry> &files);
    void setKnownEmpty(const std::string &key, const std::vector<Entry> &files);
    static size_t stateOf(const std::vector<Entry> &files);

    Master &_master;
    std::atomic<bool> _lowercaseSfv{false};
    std::mutex _mutex;
    std::condition_variable _checked;
    std::set<std::string> _checking; // paths of files whose checksum a slave computes now
    std::unordered_map<std::string, size_t> _empty;
};

} // namespace drftpd
