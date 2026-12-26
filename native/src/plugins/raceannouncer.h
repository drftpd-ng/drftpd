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

#include "releases.h"

#include "master.h"

namespace drftpd {

class RaceNames;

/** What IRC hears of the races: who is first, who joins, who leads at half time and who has won. */
class RaceAnnouncer {
public:
    explicit RaceAnnouncer(Master &master) : _master(master) {}

    /** A file that belongs to a release. */
    struct Upload {
        Entry file;
        std::string user;
        ReleaseStatus status;       // with this file
        std::vector<Entry> files;   // all that belong to the release
        bool isZip = false;         // counted by the file_id.diz, not by the .sfv
        std::string mp3Encoding = {}; // CBR or VBR
    };
    /** The configuration is that of zipscript.conf. */
    void uploaded(const Upload &upload, const Properties &config, const RaceNames &names);

    enum class Problem { Checksum, Empty, NotInSfv, Other };
    /** The path is that of the file. */
    void badFile(Problem problem, const std::string &path, const std::string &user, const std::string &detail,
                 const RaceNames &names);

private:
    struct Texts;
    /** False when it has been set before. */
    bool setFlag(const Upload &upload, const std::string &name);
    void announceStart(const Upload &upload, const Texts &texts);
    void announceJoin(const Upload &upload, const Texts &texts);
    void announceHalfway(const Upload &upload, const Texts &texts);
    void announceEnd(const Upload &upload, const Properties &config, const Texts &texts);
    void announceProgress(const Upload &upload, const Properties &config, const Texts &texts);
    /** Whether the release has got far enough since the last time. */
    bool isProgressDue(const Upload &upload, const Properties &config);
    std::string place(const User &user, bool isUpload, TransferCounts::Period period) const;

    Master &_master;
    std::mutex _mutex;
    std::map<std::string, int64_t> _ended;    // directories, for a few seconds: two last files can arrive together
    std::map<std::string, int64_t> _refused;  // paths of files that are not in the .sfv, for a minute
    struct Progress {
        int files = 0, percent = 0;
        int64_t announced = 0, touched = 0;
    };
    std::map<std::string, Progress> _progress; // of the directories
};

/** The kinds of texts for a file, the best first: "mp3.vbr", "mp3" and "audio" for "x.mp3". */
std::vector<std::string> kindsOfTexts(const std::string &fileName, const std::string &mp3Encoding);

} // namespace drftpd
