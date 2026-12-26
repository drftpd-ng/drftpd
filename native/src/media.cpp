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
#include "media.h"

#include "net.h"
#include "util.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstring>
#include <stdexcept>

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

namespace drftpd {

namespace {

/** Reads a file from any position, through one buffer. */
class FileReader {
public:
    explicit FileReader(const std::string &file) : _fd(open(file.c_str(), O_RDONLY | O_CLOEXEC)) {
        struct stat s{};
        if (!_fd || fstat(_fd.get(), &s) != 0) {
            throw std::runtime_error("Unable to read " + file + ": " + errnoText(errno));
        }
        _size = s.st_size;
    }

    int64_t size() const { return _size; }

    /** Copies up to length bytes from position; returns how many there were. */
    size_t read(int64_t position, void *to, size_t length) {
        size_t done = 0;
        while (done < length) {
            const int64_t at = position + int64_t(done);
            if (at < _start || at >= _start + int64_t(_length)) {
                const ssize_t n = pread(_fd.get(), _buffer.data(), _buffer.size(), off_t(at));
                if (n < 0) {
                    throw std::runtime_error("Read error: " + errnoText(errno));
                }
                _start = at;
                _length = size_t(n);
                if (n == 0) {
                    break;
                }
            }
            const size_t offset = size_t(at - _start);
            const size_t n = std::min(length - done, _length - offset);
            memcpy(static_cast<char *>(to) + done, _buffer.data() + offset, n);
            done += n;
        }
        return done;
    }

private:
    Fd _fd;
    int64_t _size = 0;
    int64_t _start = 0;
    size_t _length = 0;
    std::array<char, 65536> _buffer;
};

uint32_t bigEndian(const uint8_t *b) {
    return uint32_t(b[0]) << 24 | uint32_t(b[1]) << 16 | uint32_t(b[2]) << 8 | b[3];
}

/** The size of an ID3v2 tag at position with its header, 0 without one. */
int64_t id3v2Size(FileReader &in, int64_t position) {
    uint8_t b[10];
    if (in.read(position, b, sizeof b) != sizeof b || memcmp(b, "ID3", 3) != 0) {
        return 0;
    }
    return 10 + (int64_t(b[6] & 0x7F) << 21 | (b[7] & 0x7F) << 14 | (b[8] & 0x7F) << 7 | (b[9] & 0x7F));
}

// ---- MP3 ----

constexpr int KBITS[5][15] = { // by bitrate index; 0 is the free format
    {0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448}, // MPEG-1 layer I
    {0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384},    // MPEG-1 layer II
    {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320},     // MPEG-1 layer III
    {0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256},    // MPEG-2 and 2.5 layer I
    {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160},         // MPEG-2 and 2.5 layers II and III
};

struct FrameHeader {
    bool mpeg1, mpeg25;
    int layer, mode, sampleRate, bitrate, padding;
    int dataSize; // of the frame without its header, negative for the free format
};

bool parseFrameHeader(uint32_t h, FrameHeader &f) {
    const uint32_t version = h >> 19 & 3, layer = h >> 17 & 3, bitrate = h >> 12 & 15, rate = h >> 10 & 3;
    if ((h & 0xFFE00000) != 0xFFE00000 || version == 1 || layer == 0 || rate == 3) {
        return false;
    }
    static constexpr int RATES[3] = {44100, 48000, 32000};
    f.mpeg1 = version == 3;
    f.mpeg25 = version == 0;
    f.layer = int(4 - layer);
    f.mode = int(h >> 6 & 3);
    f.padding = int(h >> 9 & 1);
    f.sampleRate = RATES[rate] / (f.mpeg1 ? 1 : f.mpeg25 ? 4 : 2);
    f.bitrate = bitrate == 15 ? 0 : 1000 * KBITS[f.mpeg1 ? f.layer - 1 : f.layer == 1 ? 3 : 4][bitrate];
    if (f.layer == 1) {
        f.dataSize = (12 * f.bitrate / f.sampleRate + f.padding) * 4 - 4;
    } else {
        f.dataSize = 144 * f.bitrate / f.sampleRate / (f.mpeg1 ? 1 : 2) + f.padding - 4;
    }
    return true;
}

/** The first frame that is followed by another one, or by the end of the file. Sets position to its data. */
std::optional<FrameHeader> findFrame(FileReader &in, int64_t &position) {
    uint8_t b[4];
    FrameHeader f{}, next{};
    while (in.read(position, b, 4) == 4) {
        if (!parseFrameHeader(bigEndian(b), f)) {
            ++position;
            continue;
        }
        position += 4;
        const int64_t end = position + std::max(f.dataSize, 0);
        if (end > in.size()) {
            return std::nullopt;
        }
        const size_t n = in.read(end, b, 4);
        if (n == 0 || (n == 4 && parseFrameHeader(bigEndian(b), next))) {
            return f;
        }
    }
    return std::nullopt;
}

/** The text of an ID3v1 field: UTF-8 when it is valid, otherwise Latin-1 as in the standard. */
std::string tagText(const char *bytes, size_t length) {
    auto blank = [](char c) { return static_cast<unsigned char>(c) <= ' '; };
    while (length > 0 && blank(bytes[length - 1])) {
        --length;
    }
    while (length > 0 && blank(*bytes)) {
        ++bytes;
        --length;
    }
    std::string text(bytes, length);
    if (isValidUtf8(text)) {
        return text;
    }
    std::string utf8;
    for (char c : text) {
        appendUtf8(utf8, static_cast<unsigned char>(c));
    }
    return utf8;
}

std::optional<Id3Tag> readId3v1(FileReader &in) {
    char b[128];
    if (in.size() < int64_t(sizeof b) || in.read(in.size() - int64_t(sizeof b), b, sizeof b) != sizeof b
            || memcmp(b, "TAG", 3) != 0) {
        return std::nullopt;
    }
    Id3Tag tag;
    tag.title = tagText(b + 3, 30);
    tag.artist = tagText(b + 33, 30);
    tag.album = tagText(b + 63, 30);
    tag.year = tagText(b + 93, 4);
    tag.comment = tagText(b + 97, 28);
    tag.track = int8_t(b[126]);
    tag.genre = int8_t(b[127]);
    return tag;
}

// ---- FLAC ----

constexpr size_t MAX_COMMENT = 65536; // longer ones are pictures

/** The comments of one block, which ends at end. */
void readFlacComments(FileReader &in, int64_t position, int64_t end, FlacInfo &info) {
    auto number = [&] {
        uint8_t b[4];
        if (position + 4 > end || in.read(position, b, 4) != 4) {
            throw std::runtime_error("The comments of the FLAC file are damaged");
        }
        position += 4;
        return int64_t(uint32_t(b[3]) << 24 | uint32_t(b[2]) << 16 | uint32_t(b[1]) << 8 | b[0]);
    };
    info.album = info.artist = info.genre = info.title = info.year = "";
    info.track = 0;
    position += number(); // the name of the encoder
    std::string track;
    std::pair<const char *, std::string *> wanted[] = {{"Title", &info.title}, {"Artist", &info.artist},
            {"Album", &info.album}, {"Date", &info.year}, {"Genre", &info.genre}, {"Track", &track}};
    std::vector<std::string> seen;
    for (int64_t count = number(); count > 0; --count) {
        const int64_t length = number();
        if (length > end - position) {
            throw std::runtime_error("The comments of the FLAC file are damaged");
        }
        if (length <= int64_t(MAX_COMMENT)) {
            std::string entry(size_t(length), '\0');
            if (in.read(position, entry.data(), entry.size()) != entry.size()) {
                throw std::runtime_error("The comments of the FLAC file are cut off");
            }
            const size_t equals = entry.find('=');
            for (auto &[name, value] : wanted) {
                // the first one counts
                if (value && equals != std::string::npos
                        && equalsIgnoreCase(std::string_view(entry).substr(0, equals), name)) {
                    *value = entry.substr(equals + 1);
                    value = nullptr;
                }
            }
        }
        position += length;
    }
    int digits = 0; // "7", or the 7 of "7/12"
    for (; digits < 6 && size_t(digits) < track.size() && track[size_t(digits)] >= '0' && track[size_t(digits)] <= '9';
            ++digits) {
        info.track = info.track * 10 + (track[size_t(digits)] - '0');
    }
}

} // namespace

std::optional<Mp3Info> readMp3(const std::string &file) {
    FileReader in(file);
    int64_t position = id3v2Size(in, 0);
    std::optional<FrameHeader> f = findFrame(in, position);
    if (!f) {
        return std::nullopt;
    }
    Mp3Info info;
    info.sampleRate = std::to_string(f->sampleRate / 1000);
    if (f->sampleRate % 1000 != 0) { // 44.1, 22.05 or 11.025
        std::string fraction = std::to_string(1000 + f->sampleRate % 1000).substr(1);
        info.sampleRate += "." + fraction.substr(0, fraction.find_last_not_of('0') + 1);
    }
    info.sampleRate += " kHz";
    static constexpr const char *MODES[4] = {"Stereo", "Joint stereo", "Dual channel", "Single channel"};
    info.stereoMode = MODES[f->mode];

    // A variable bitrate is announced in the first frame, by one of two headers
    uint8_t data[128]{};
    in.read(position, data, size_t(std::clamp(f->dataSize, 0, int(sizeof data))));
    const uint8_t *xing = data + (f->mpeg1 ? (f->mode == 3 ? 17 : 32) : (f->mode == 3 ? 9 : 17));
    const uint8_t *vbri = data + 32;
    bool variable = false;
    int64_t frames = 0, bytes = 0;
    if (memcmp(xing, "Xing", 4) == 0) {
        variable = true;
        const uint8_t *next = xing + 8;
        if (xing[7] & 1) {
            frames = int32_t(bigEndian(next));
            next += 4;
        }
        if (xing[7] & 2) {
            bytes = int32_t(bigEndian(next));
        }
    }
    if (memcmp(vbri, "VBRI", 4) == 0) {
        variable = true;
        bytes = int32_t(bigEndian(vbri + 10));
        frames = int32_t(bigEndian(vbri + 14));
    }
    info.encoding = variable ? "VBR" : "CBR";
    if (variable) {
        const double samples = (f->layer == 1 ? 384.0 : 1152.0) / (f->mpeg1 ? 1 : 2);
        const float frameMillis = float(samples / f->sampleRate * 1000);
        if (frames > 0) { // otherwise the header does not say
            info.runtime = float(frames) * frameMillis;
            const float kbits = float(std::max<int64_t>(bytes, 0) * 8) / info.runtime;
            info.bitrate = int32_t(std::min(kbits, 1e6f)) * 1000;
        }
    } else {
        // The same for every version, although the frames of MPEG-2 layer III are half as long: the master shows
        // these numbers next to those of its other slaves
        static constexpr float MILLIS[2][3] = {{8.707483f, 12.0f, 8.0f}, {26.12245f, 36.0f, 24.0f}};
        const int factor = f->mpeg1 ? 1 : f->mpeg25 ? 4 : 2;
        const int rate = f->sampleRate * factor;
        const int64_t frameSize = f->dataSize + 4 - f->padding;
        const int64_t count = frameSize > 0 ? in.size() / frameSize : 0;
        info.runtime = float(count) * MILLIS[f->layer == 1 ? 0 : 1][rate == 44100 ? 0 : rate == 32000 ? 1 : 2];
        info.bitrate = f->bitrate;
    }
    info.tag = readId3v1(in);
    return info;
}

FlacInfo readFlac(const std::string &file) {
    FileReader in(file);
    int64_t position = 0;
    while (int64_t tag = id3v2Size(in, position)) {
        position += tag;
    }
    char sync[4];
    if (in.read(position, sync, 4) != 4 || memcmp(sync, "fLaC", 4) != 0) {
        throw std::runtime_error("Could not find Stream Sync");
    }
    position += 4;
    FlacInfo info;
    for (bool last = false; !last;) {
        uint8_t b[34];
        if (in.read(position, b, 4) != 4) {
            throw std::runtime_error("The FLAC file is cut off");
        }
        last = b[0] & 0x80;
        const int type = b[0] & 0x7F;
        const int64_t length = bigEndian(b) & 0xFFFFFF;
        position += 4;
        if (position + length > in.size()) {
            throw std::runtime_error("The FLAC file is cut off");
        }
        if (type == 0) { // stream info
            if (length < int64_t(sizeof b) || in.read(position, b, sizeof b) != sizeof b) {
                throw std::runtime_error("The stream info of the FLAC file is damaged");
            }
            info.sampleRate = int32_t(b[10] << 12 | b[11] << 4 | b[12] >> 4);
            info.channels = (b[12] >> 1 & 7) + 1;
            const int64_t samples = int64_t(b[13] & 15) << 32 | bigEndian(b + 14);
            info.runtime = info.sampleRate > 0 ? float(samples) / float(info.sampleRate) : 0;
        } else if (type == 4) {
            readFlacComments(in, position, position + length, info);
        }
        position += length;
    }
    return info;
}

std::optional<std::string> findImdbUrl(std::string_view nfo) {
    static constexpr std::string_view TITLE = "/title/tt";
    std::string text(nfo);
    for (char &c : text) {
        c = char(c >= 'A' && c <= 'Z' ? c + 32 : c);
    }
    // of the first line that has one, the last
    std::string id;
    for (size_t at = text.find(TITLE); at != std::string::npos; at = text.find(TITLE, at + 1)) {
        const size_t digits = at + TITLE.size();
        const size_t end = std::min(text.find_first_not_of("0123456789", digits), text.size());
        if (end > digits) {
            id = text.substr(digits - 2, end - digits + 2);
        }
        const size_t next = text.find(TITLE, at + 1);
        if (!id.empty() && text.find_first_of("\r\n", at) < next) {
            break;
        }
    }
    if (id.empty()) {
        return std::nullopt;
    }
    return "https://imdb.com/title/" + id;
}

} // namespace drftpd
