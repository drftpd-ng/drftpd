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

#include <cstdint>
#include <map>
#include <optional>
#include <string>
#include <string_view>
#include <vector>

namespace drftpd {

struct Id3Tag {
    int8_t genre = -1;
    int8_t track = 0;
    std::string artist, album, title, comment, year;
};

struct Mp3Info {
    int32_t bitrate = 0; // bits per second
    float runtime = 0;   // milliseconds
    std::string encoding, sampleRate, stereoMode;
    std::optional<Id3Tag> tag;
};

/** Reads the first frame and the ID3v1 tag of an MP3; nothing when it is not an MP3. */
std::optional<Mp3Info> readMp3(const std::string &file);

struct FlacInfo {
    int32_t channels = 0;
    int32_t sampleRate = 0;
    float runtime = 0; // seconds
    int32_t track = 0;
    std::string album, artist, genre, title, year;
};

/** Reads the stream info and the comments of a FLAC. Throws std::runtime_error when it is not one. */
FlacInfo readFlac(const std::string &file);

/** The IMDB address in an NFO, in the form that the master stores; nothing without one. */
std::optional<std::string> findImdbUrl(std::string_view nfo);

struct MediaInfo {
    using Section = std::map<std::string, std::string>;

    bool sampleOk = true;
    int64_t fileSize = 0;
    int64_t calculatedSize = 0; // only when the sample is not ok
    std::string realFormat, uploadedFormat; // only when the extension does not fit the content
    std::optional<Section> general;
    std::vector<Section> video, audio, subtitles;
    std::vector<std::string> compliance; // the "General compliance" lines
};

/** Whether the program mediainfo can be started. */
bool hasMediaInfo();
/** Runs mediainfo on a video and checks the size of the sample; nothing when mediainfo failed. */
std::optional<MediaInfo> readMediaInfo(const std::string &file);

/** Reads what mediainfo prints. */
MediaInfo parseMediaInfo(std::string_view output);
/** Checks an MP4, MKV or AVI against what mediainfo said about it, and its content against its extension. */
void checkSample(MediaInfo &info, const std::string &file);

} // namespace drftpd
