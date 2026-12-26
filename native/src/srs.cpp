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
#include "srr.h"

#include "crc32.h"
#include "messages.h"
#include "net.h"
#include "util.h"

#include <algorithm>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <optional>
#include <thread>

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

/*
 * The content of an SRS (ReSample) file: the structure of a video sample without the video and audio data, plus size,
 * CRC32 and the first bytes of every track. With it and the full video, pyReSample can rebuild the sample.
 *
 * Written from the container specifications and section XII of the SRR format description. That section leaves open
 * where the SRS blocks go in each container and which elements lose their data; both follow pyReSample (MIT licence,
 * https://github.com/srrDB/pyrescene). No code was copied from it.
 */
namespace drftpd {

namespace {

constexpr int64_t MAX_SAMPLE_BYTES = 512LL << 20;
constexpr int64_t MIN_SAMPLE_BYTES = 14;
constexpr size_t MAX_SRS_BYTES = 4 << 20;
constexpr size_t MAX_TRACKS = 128;
constexpr size_t MAX_NAME = 1024;
constexpr const char *APP_NAME = "DrFTPD";

/** The sample can't be used. */
struct BadSample : std::runtime_error {
    using std::runtime_error::runtime_error;
};

/** The sample is not the file any more that it was at the start. */
struct ChangedSample : std::runtime_error {
    ChangedSample() : std::runtime_error("the sample was moved or changed while it was read") {}
};

std::string atOffset(int64_t offset) {
    return " at offset " + std::to_string(offset);
}

int64_t u32le(const char *b) {
    int64_t v = 0;
    for (int i = 3; i >= 0; --i) {
        v = v << 8 | uint8_t(b[i]);
    }
    return v;
}

int64_t u32be(const char *b) {
    int64_t v = 0;
    for (int i = 0; i < 4; ++i) {
        v = v << 8 | uint8_t(b[i]);
    }
    return v;
}

int64_t s64be(const char *b) {
    return int64_t(uint64_t(u32be(b)) << 32 | uint64_t(u32be(b + 4)));
}

void appendLe(std::string &out, uint64_t v, int bytes) {
    for (int i = 0; i < bytes; ++i) {
        out += char(v >> (8 * i));
    }
}

/** One track: its number, the size of its data, and its first bytes, which tell where the sample was cut from. */
class Track {
public:
    explicit Track(int64_t number) : _number(number) {}

    /** The most data of one block that addBlockSignature() looks at. */
    static constexpr size_t MAX_BLOCK_SIGNATURE = 39 * 256;

    int64_t number() const { return _number; }
    int64_t dataLength() const { return _dataLength; }
    const std::string &signature() const { return _signature; }
    size_t missingSignature() const { return SIZE - std::min(SIZE, _signature.size()); }

    void addDataLength(int64_t length) { _dataLength += length; }
    void addSignature(std::string_view data) { _signature += data.substr(0, missingSignature()); }

    /**
     * Adds the start of a Matroska block. pyReSample makes the signature longer, in steps of 256 bytes, while it ends
     * in text: the encoder options at the start of a video are the same in many files. When 39 steps are still text
     * it is a subtitle track, which gets 256 bytes.
     */
    void addBlockSignature(std::string_view head, int64_t dataLength) {
        const int64_t already = int64_t(_signature.size());
        int64_t length = int64_t(SIZE) - already;
        for (int64_t step = 1; step <= 39; ++step) {
            const int64_t end = int64_t(SIZE) * step - already;
            int64_t from = end - 64;
            if (from < 0) { // as pyReSample: counts from the end of the block
                from = std::max<int64_t>(0, dataLength + from);
            }
            if (!isText(head, from, end)) {
                length = end;
                break;
            }
        }
        _signature += head.substr(0, size_t(length));
    }

private:
    static constexpr size_t SIZE = 256;

    /** Nothing at all counts as text: a short block does not end the search. */
    static bool isText(std::string_view data, int64_t from, int64_t to) {
        for (int64_t i = from; i < std::min(to, int64_t(data.size())); ++i) {
            if (uint8_t(data[size_t(i)]) >= 0x80) {
                return false;
            }
        }
        return true;
    }

    int64_t _number;
    int64_t _dataLength = 0;
    std::string _signature;
};

/**
 * The SRS file being built: the structure copied from the sample, the place where the SRS blocks go, and the tracks.
 * Its limit also bounds the number of elements that are walked, because each one copies at least its header here.
 */
class Output {
public:
    void checkRoom(int64_t more) const {
        if (more > int64_t(MAX_SRS_BYTES - _data.size())) {
            throw BadSample("more than " + std::to_string(MAX_SRS_BYTES) + " bytes of container data");
        }
    }

    void add(std::string_view data) {
        checkRoom(int64_t(data.size()));
        _data += data;
    }

    const std::string &data() const { return _data; }

    /** The SRS blocks go here, or some bytes earlier. A sample with two such places is not supported. */
    void markInsertPoint(const char *what, size_t before = 0) {
        if (_insertAt) {
            throw BadSample("unsupported: more than one " + std::string(what));
        }
        _insertAt = _data.size() - before;
    }

    bool hasInsertPoint() const { return bool(_insertAt); }

    Track *findTrack(int64_t number) {
        for (Track &t : _tracks) {
            if (t.number() == number) {
                return &t;
            }
        }
        return nullptr;
    }

    Track &track(int64_t number) {
        if (Track *known = findTrack(number)) {
            return *known;
        }
        if (number < 0 || number > 0xffffffffLL) {
            throw BadSample("track number out of range");
        }
        if (_tracks.size() >= MAX_TRACKS) {
            throw BadSample("more than " + std::to_string(MAX_TRACKS) + " tracks");
        }
        return _tracks.emplace_back(number);
    }

    const std::deque<Track> &tracks() const { return _tracks; }

    int64_t trackBytes() const {
        int64_t total = 0;
        for (const Track &t : _tracks) {
            total += t.dataLength();
        }
        return total;
    }

    std::string assemble(const std::string &blocks) const {
        checkRoom(int64_t(blocks.size()));
        return _data.substr(0, *_insertAt) + blocks + _data.substr(*_insertAt);
    }

private:
    std::string _data;
    std::optional<size_t> _insertAt;
    std::deque<Track> _tracks; // references to its elements stay valid
};

/** Reads a sample once, from start to end, at a limited rate, and computes the CRC32 of the whole file. */
class Input {
public:
    Input(const std::string &file, const SampleLimits &limits)
        : _path(file), _limits(limits), _fd(open(file.c_str(), O_RDONLY | O_CLOEXEC)) {
        if (!_fd || fstat(_fd.get(), &_state) != 0) {
            throw SlaveError(errno == ENOENT ? ErrorKind::FileNotFound : ErrorKind::IO,
                    "Unable to read " + file + ": " + errnoText(errno));
        }
    }

    int64_t size() const { return _state.st_size; }
    int64_t position() const { return _loaded - int64_t(_buffer.size() - _next); }
    int64_t remaining() const { return size() - position(); }

    uint8_t read() {
        if (_next == _buffer.size()) {
            fill();
        }
        return uint8_t(_buffer[_next++]);
    }

    void copy(int64_t length, Output &out) {
        checkLength(length);
        out.checkRoom(length);
        each(length, [&](std::string_view part) { out.add(part); });
    }

    /** Reads past data of the track, or past data that no SRS file keeps. */
    void skip(int64_t length, Track *track = nullptr) {
        checkLength(length);
        each(length, [&](std::string_view part) {
            if (track) {
                track->addSignature(part);
            }
        });
    }

    std::string take(size_t length) {
        checkLength(int64_t(length));
        std::string data;
        data.reserve(length);
        each(int64_t(length), [&](std::string_view part) { data += part; });
        return data;
    }

    /** Reads a few bytes anywhere in the file. */
    std::string readAt(int64_t offset, size_t length) {
        if (offset < 0 || offset > size() - int64_t(length)) {
            throw BadSample("track data outside the file");
        }
        std::string data(length, '\0');
        load(offset, data);
        return data;
    }

    /** Throws when the file is not the one any more that was opened. */
    void checkUnchanged() const {
        struct stat now{};
        if (stat(_path.c_str(), &now) != 0) {
            if (errno == ENOENT) {
                throw ChangedSample();
            }
            throw SlaveError(ErrorKind::IO, "Unable to read " + _path + ": " + errnoText(errno));
        }
#ifdef __APPLE__
        const timespec &a = now.st_mtimespec, &b = _state.st_mtimespec;
#else
        const timespec &a = now.st_mtim, &b = _state.st_mtim;
#endif
        if (now.st_dev != _state.st_dev || now.st_ino != _state.st_ino || now.st_size != _state.st_size
                || a.tv_sec != b.tv_sec || a.tv_nsec != b.tv_nsec) {
            throw ChangedSample();
        }
    }

    uint32_t crc() const { return _crc; } // of what was read so far

private:
    template <typename Use>
    void each(int64_t length, Use use) {
        while (length > 0) {
            if (_next == _buffer.size()) {
                fill();
            }
            const size_t n = size_t(std::min<int64_t>(length, int64_t(_buffer.size() - _next)));
            use(std::string_view(_buffer).substr(_next, n));
            _next += n;
            length -= int64_t(n);
        }
    }

    void checkLength(int64_t length) const {
        if (length < 0 || length > remaining()) {
            throw BadSample("truncated: element" + atOffset(position()) + " runs past the end of the file");
        }
    }

    void fill() {
        if (_loaded >= size()) {
            throw BadSample("truncated: unexpected end of file");
        }
        std::this_thread::sleep_until(_start + std::chrono::duration_cast<Clock::duration>(
                std::chrono::duration<double>(double(_loaded) / double(_limits.bytesPerSecond))));
        _buffer.resize(size_t(std::min<int64_t>(1 << 20, size() - _loaded)));
        _next = _buffer.size(); // nothing to read yet if load() throws
        load(_loaded, _buffer);
        _crc = crc32(_crc, _buffer.data(), _buffer.size());
        _loaded += int64_t(_buffer.size());
        _next = 0;
    }

    void load(int64_t offset, std::string &data) {
        checkUnchanged();
        for (size_t done = 0; done < data.size();) {
            const ssize_t n = pread(_fd.get(), data.data() + done, data.size() - done, off_t(offset + int64_t(done)));
            if (n < 0 && errno == EINTR) {
                continue;
            }
            if (n < 0) {
                throw SlaveError(ErrorKind::IO, "Unable to read " + _path + ": " + errnoText(errno));
            }
            if (n == 0) {
                throw ChangedSample();
            }
            done += size_t(n);
        }
        if (Clock::now() - _start > std::chrono::seconds(_limits.seconds)) {
            throw BadSample("reading took too long, gave up" + atOffset(offset));
        }
    }

    const std::string _path;
    const SampleLimits _limits;
    Fd _fd;
    struct stat _state{};
    const Clock::time_point _start = Clock::now();
    std::string _buffer;
    size_t _next = 0;
    int64_t _loaded = 0;
    uint32_t _crc = 0;
};

/** One container format: what an SRS file keeps of it, and how the SRS blocks look in it. */
class Container {
public:
    virtual ~Container() = default;
    /** Reads the whole sample, copies everything but the track data, and collects the tracks. */
    virtual void walk(Input &in, Output &out) = 0;
    /** What can only be known when the whole file was read. */
    virtual void finish(Input &, Output &) {}
    virtual std::string blocks(const std::string &fileData, const std::vector<std::string> &trackData) const = 0;
};

// ---- Matroska: EBML elements. Containers are stepped into, nothing is nested in memory ----

class Mkv : public Container {
public:
    static constexpr uint32_t EBML = 0x1A45DFA3;

    void walk(Input &in, Output &out) override {
        while (in.remaining() > 0) {
            const int64_t offset = in.position();
            const uint32_t id = readId(in, out);
            if (offset == 0 && id != EBML) {
                throw BadSample("no EBML header");
            }
            const int64_t length = readSize(in, out);
            if (length < 0 && id != SEGMENT) {
                throw BadSample("unsupported: element of unknown size" + atOffset(offset));
            }
            if (length > in.remaining()) {
                throw BadSample("truncated: element" + atOffset(offset) + " runs past the end of the file");
            }
            switch (id) {
            case SEGMENT:
                out.markInsertPoint("segment");
                break;
            case CLUSTER: case BLOCK_GROUP: case TRACKS: case TRACK_ENTRY: case ATTACHMENTS: case ATTACHED_FILE:
                break; // the next element is its first child
            case BLOCK: case SIMPLE_BLOCK:
                block(in, out, offset, length);
                break;
            case FILE_DATA:
                in.skip(length);
                break;
            case TRACK_NUMBER: {
                if (length < 1 || length > 8) {
                    throw BadSample("bad track number" + atOffset(offset));
                }
                const size_t before = out.data().size();
                in.copy(length, out);
                uint64_t number = 0;
                for (size_t i = before; i < out.data().size(); ++i) {
                    number = number << 8 | uint8_t(out.data()[i]);
                }
                out.track(int64_t(number));
                break;
            }
            default:
                in.copy(length, out);
            }
        }
    }

    std::string blocks(const std::string &fileData, const std::vector<std::string> &trackData) const override {
        std::string children;
        add(children, "ju", fileData);
        for (const std::string &data : trackData) {
            add(children, "ku", data);
        }
        std::string all;
        add(all, "\x1Fiuv", children);
        return all;
    }

private:
    enum Id : uint32_t {
        SEGMENT = 0x18538067, CLUSTER = 0x1F43B675, BLOCK_GROUP = 0xA0, BLOCK = 0xA1, SIMPLE_BLOCK = 0xA3,
        TRACKS = 0x1654AE6B, TRACK_ENTRY = 0xAE, TRACK_NUMBER = 0xD7, ATTACHMENTS = 0x1941A469,
        ATTACHED_FILE = 0x61A7, FILE_DATA = 0x465C
    };
    enum Lacing { NONE, XIPH, FIXED, EBML_LACING };

    static void block(Input &in, Output &out, int64_t offset, int64_t length) {
        const int64_t end = in.position() + length;
        const int64_t number = readSize(in, out);
        copyByte(in, out);
        copyByte(in, out);
        const int lacing = copyByte(in, out) >> 1 & 3;
        if (lacing != NONE) { // the frame sizes belong to the header of the block
            const int frames = copyByte(in, out) + 1;
            if (lacing == XIPH) {
                for (int i = 0; i < frames - 1; ++i) {
                    while (copyByte(in, out) == 0xff) {
                    }
                }
            } else if (lacing == EBML_LACING) {
                if (frames == 1) {
                    throw BadSample("unsupported: EBML lacing with one frame" + atOffset(offset));
                }
                for (int i = 0; i < frames - 1; ++i) {
                    readSize(in, out);
                }
            }
        }
        int64_t data = end - in.position();
        if (data < 0) {
            throw BadSample("block" + atOffset(offset) + " shorter than its header");
        }
        Track &track = out.track(number);
        track.addDataLength(data);
        if (track.missingSignature() > 0) {
            const std::string head = in.take(size_t(std::min(data, int64_t(Track::MAX_BLOCK_SIGNATURE))));
            track.addBlockSignature(head, data);
            data -= int64_t(head.size());
        }
        in.skip(data);
    }

    static uint8_t copyByte(Input &in, Output &out) {
        const char b = char(in.read());
        out.add({&b, 1});
        return uint8_t(b);
    }

    /** Position of the first bit that is set, from 1; 9 for a zero byte: how many bytes a number has. */
    static int widthOf(uint8_t first) {
        int width = 1;
        while (width < 9 && !(first & (0x100 >> width))) {
            ++width;
        }
        return width;
    }

    static uint32_t readId(Input &in, Output &out) {
        const int64_t offset = in.position();
        uint32_t id = copyByte(in, out);
        const int width = widthOf(uint8_t(id));
        if (width > 4) {
            throw BadSample("bad element ID" + atOffset(offset));
        }
        for (int i = 1; i < width; ++i) {
            id = id << 8 | copyByte(in, out);
        }
        return id;
    }

    /** A number of variable size, or -1 when all its bits are set ("unknown size"). */
    static int64_t readSize(Input &in, Output &out) {
        const int64_t offset = in.position();
        const uint8_t first = copyByte(in, out);
        const int width = widthOf(first);
        if (width > 8) {
            throw BadSample("bad element size" + atOffset(offset));
        }
        int64_t value = first & (0xff >> width);
        for (int i = 1; i < width; ++i) {
            value = value << 8 | copyByte(in, out);
        }
        return value == (int64_t(1) << (7 * width)) - 1 ? -1 : value;
    }

    static void add(std::string &out, const char *id, const std::string &content) {
        out += id;
        const uint64_t size = content.size();
        int width = 1;
        while (size >= (uint64_t(1) << (7 * width)) - 1) { // all bits set is reserved
            ++width;
        }
        const uint64_t coded = size | uint64_t(1) << (7 * width);
        for (int i = width - 1; i >= 0; --i) {
            out += char(coded >> (8 * i));
        }
        out += content;
    }
};

// ---- AVI: RIFF chunks. The SRS blocks are chunks at the start of LIST movi ----

class Avi : public Container {
public:
    void walk(Input &in, Output &out) override {
        while (in.remaining() > 0) {
            const int64_t offset = in.position();
            in.copy(8, out);
            const std::string header = out.data().substr(out.data().size() - 8);
            const std::string id = header.substr(0, 4);
            const int64_t length = u32le(header.data() + 4);
            if (!std::all_of(id.begin(), id.end(), isIdCharacter) || (offset == 0 && id != "RIFF")) {
                throw BadSample("bad chunk" + atOffset(offset));
            }
            if (length > in.remaining()) {
                throw BadSample("truncated: chunk" + atOffset(offset) + " runs past the end of the file");
            }
            if (id == "RIFF" || id == "LIST") {
                if (length < 4) {
                    throw BadSample("bad list" + atOffset(offset));
                }
                in.copy(4, out);
                const std::string type = out.data().substr(out.data().size() - 4);
                if (offset == 0 && type != "AVI ") {
                    throw BadSample("unsupported: RIFF file that is not an AVI");
                }
                if (id == "LIST" && type == "movi") {
                    out.markInsertPoint("movi list");
                }
                continue; // the next chunk is its first child
            }
            if (isDigit(id[0]) && isDigit(id[1])) { // "00dc", "01wb": data of a stream
                Track &track = out.track((id[0] - '0') * 10 + id[1] - '0');
                track.addDataLength(length);
                in.skip(length, &track);
            } else {
                in.copy(length, out);
            }
            if (length & 1) {
                in.copy(1, out); // the padding byte is not always 0
            }
        }
    }

    std::string blocks(const std::string &fileData, const std::vector<std::string> &trackData) const override {
        std::string all;
        add(all, "SRSF", fileData);
        for (const std::string &data : trackData) {
            add(all, "SRST", data);
        }
        return all;
    }

private:
    static bool isDigit(char c) { return c >= '0' && c <= '9'; }
    static bool isIdCharacter(char c) {
        return c == ' ' || isDigit(c) || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    static void add(std::string &out, const char *id, const std::string &content) {
        out += id;
        appendLe(out, content.size(), 4);
        out += content;
        if (content.size() & 1) {
            out += '\0';
        }
    }
};

// ---- MP4: ISO base media file format. The SRS blocks are boxes in front of mdat ----

/**
 * Where the data of a track is only follows from the sample tables in moov, which can come after mdat: the first bytes
 * of the tracks are read at the end. Supported is what those tables describe completely: one mdat box that holds the
 * data of the tracks and nothing else.
 */
class Mp4 : public Container {
public:
    void walk(Input &in, Output &out) override {
        while (in.remaining() > 0) {
            const int64_t offset = in.position();
            in.copy(8, out);
            const std::string start = out.data().substr(out.data().size() - 8);
            const std::string type = start.substr(4);
            int64_t size = u32be(start.data());
            size_t headerSize = 8;
            if (size == 1) {
                in.copy(8, out);
                headerSize = 16;
                size = s64be(out.data().data() + out.data().size() - 8);
            } else if (size == 0) {
                // up to the end of the file; 8 zero bytes in front of mdat are found in real samples
                size = type == std::string(4, '\0') ? 8 : in.size() - offset;
            }
            if (size < int64_t(headerSize)) {
                throw BadSample("bad box size" + atOffset(offset));
            }
            const int64_t length = size - int64_t(headerSize);
            if (length > in.remaining()) {
                throw BadSample("truncated: box" + atOffset(offset) + " runs past the end of the file");
            }
            if (type == "mdat") {
                out.markInsertPoint("mdat box", headerSize);
                _mediaBytes = length;
                in.skip(length);
                continue;
            }
            if (type == "moov" || type == "trak" || type == "mdia" || type == "minf" || type == "stbl") {
                continue; // the next box is its first child
            }
            if (type == "moof") {
                throw BadSample("unsupported: fragmented MP4");
            }
            if (type == "stz2") {
                throw BadSample("unsupported: compact sample size box");
            }
            const size_t before = out.data().size();
            in.copy(length, out);
            if (type == "tkhd") {
                header(out.data().substr(before), out, offset);
            } else if (type == "stsz" || type == "stsc" || type == "stco" || type == "co64") {
                table(type, out.data().substr(before), offset);
            }
        }
    }

    void finish(Input &in, Output &out) override {
        for (const Tables &t : _tables) {
            if (!t.sizes || !t.chunks || !t.offsets) {
                throw BadSample(nameOf(t) + " has no sample tables");
            }
            t.track->addDataLength(dataLength(t, in.size()));
            readSignature(t, in);
        }
        if (out.trackBytes() != _mediaBytes) {
            throw BadSample("the tracks have " + std::to_string(out.trackBytes()) + " bytes, the mdat box "
                    + std::to_string(_mediaBytes));
        }
    }

    std::string blocks(const std::string &fileData, const std::vector<std::string> &trackData) const override {
        std::string all;
        add(all, "SRSF", fileData);
        for (const std::string &data : trackData) {
            add(all, "SRST", data);
        }
        return all;
    }

private:
    /** The content of the boxes with the sample tables of one track. */
    struct Tables {
        Track *track;
        std::optional<std::string> sizes, chunks, offsets;
        bool wideOffsets = false;
    };

    static std::string nameOf(const Tables &t) { return "track " + std::to_string(t.track->number()); }

    void header(const std::string &tkhd, Output &out, int64_t offset) {
        // version 0: version and flags 4, creation time 4, modification time 4, track ID 4
        if (tkhd.size() < 16) {
            throw BadSample("bad tkhd box" + atOffset(offset));
        }
        if (tkhd[0] != 0) {
            throw BadSample("unsupported: tkhd box version " + std::to_string(int8_t(tkhd[0])));
        }
        const int64_t id = u32be(tkhd.data() + 12);
        if (out.findTrack(id)) {
            throw BadSample("track " + std::to_string(id) + " appears twice");
        }
        _tables.push_back({&out.track(id), {}, {}, {}});
    }

    void table(const std::string &type, std::string box, int64_t offset) {
        if (_tables.empty()) {
            throw BadSample(type + " box outside a track" + atOffset(offset));
        }
        // version and flags 4, then for stsz a common sample size 4, then the number of entries 4
        const size_t first = type == "stsz" ? 12 : 8;
        if (box.size() < first) {
            throw BadSample("bad " + type + " box" + atOffset(offset));
        }
        const int64_t entry = type == "stsz" ? (u32be(box.data() + 4) ? 0 : 4) : type == "stsc" ? 12
                : type == "co64" ? 8 : 4;
        if (u32be(box.data() + first - 4) * entry > int64_t(box.size() - first)) {
            throw BadSample(type + " box" + atOffset(offset) + " has more entries than bytes");
        }
        Tables &t = _tables.back();
        std::optional<std::string> &place = type == "stsz" ? t.sizes : type == "stsc" ? t.chunks : t.offsets;
        if (place) {
            throw BadSample("two " + type + " boxes in one track");
        }
        place = std::move(box);
        t.wideOffsets = t.wideOffsets || type == "co64";
    }

    static int64_t dataLength(const Tables &t, int64_t fileSize) {
        const int64_t common = u32be(t.sizes->data() + 4), count = u32be(t.sizes->data() + 8);
        int64_t total = 0;
        if (common != 0) {
            total = count > fileSize / common ? fileSize + 1 : common * count;
        } else {
            for (int64_t i = 0; i < count; ++i) {
                total += u32be(t.sizes->data() + 12 + 4 * i);
            }
        }
        if (total > fileSize) {
            throw BadSample(nameOf(t) + " is larger than the file");
        }
        return total;
    }

    /**
     * Collects the first bytes of a track. A chunk is a run of samples stored together; stsc says how many samples the
     * chunks have, as runs of chunks. Every step uses up a sample, a chunk or signature bytes, so the loops end.
     */
    static void readSignature(const Tables &t, Input &in) {
        const char *sizes = t.sizes->data(), *chunks = t.chunks->data(), *offsets = t.offsets->data();
        const int64_t common = u32be(sizes + 4), sampleCount = u32be(sizes + 8);
        const int64_t chunkCount = u32be(offsets + 4), runCount = u32be(chunks + 4);
        Track &track = *t.track;
        int64_t sample = 0, run = -1;
        for (int64_t chunk = 0; chunk < chunkCount && sample < sampleCount && track.missingSignature() > 0; ++chunk) {
            while (run + 1 < runCount && u32be(chunks + 8 + 12 * (run + 1)) <= chunk + 1) {
                ++run;
            }
            if (run < 0) {
                throw BadSample(nameOf(t) + " has chunks without samples");
            }
            const int64_t inChunk = std::min(u32be(chunks + 8 + 12 * run + 4), sampleCount - sample);
            const int64_t missing = int64_t(track.missingSignature());
            int64_t bytes = 0;
            for (int64_t i = 0; i < inChunk && bytes < missing; ++i) {
                bytes += common != 0 ? common : u32be(sizes + 12 + 4 * (sample + i));
            }
            sample += inChunk;
            if (bytes > 0) {
                const int64_t offset = t.wideOffsets ? s64be(offsets + 8 + 8 * chunk) : u32be(offsets + 8 + 4 * chunk);
                track.addSignature(in.readAt(offset, size_t(std::min(bytes, missing))));
            }
        }
    }

    static void add(std::string &out, const char *type, const std::string &content) {
        const uint32_t size = uint32_t(8 + content.size());
        for (int shift = 24; shift >= 0; shift -= 8) {
            out += char(size >> shift);
        }
        out += type;
        out += content;
    }

    std::vector<Tables> _tables;
    int64_t _mediaBytes = 0;
};

// ---- the two blocks that every SRS file has, little endian in every container ----

/** FLAGS 2, APPLICATION_NAME_SIZE 2, APPLICATION_NAME, FILE_NAME_SIZE 2, FILE_NAME, SAMPLE_SIZE 8, CRC32 4 */
std::string fileData(const std::string &name, int64_t size, uint32_t crc) {
    if (name.size() > MAX_NAME) {
        throw BadSample("file name too long");
    }
    std::string b;
    appendLe(b, 3, 2); // "simple block fix" and "attachments removed", the flags that pyReSample always sets
    appendLe(b, strlen(APP_NAME), 2);
    b += APP_NAME;
    appendLe(b, name.size(), 2);
    b += name;
    appendLe(b, uint64_t(size), 8);
    appendLe(b, crc, 4);
    return b;
}

/** FLAGS 2, TRACK_NUMBER 2 or 4, TRACK_SIZE 4, MATCH_OFFSET 8, SIG_SIZE 2, SIGNATURE */
std::string trackData(const Track &track) {
    const bool big = track.number() > 0xffff;
    std::string b;
    appendLe(b, big ? 8 : 0, 2); // 8: TRACK_NUMBER has 4 bytes
    appendLe(b, uint64_t(track.number()), big ? 4 : 2);
    appendLe(b, uint64_t(track.dataLength()), 4);
    appendLe(b, 0, 8); // unknown: that takes the full video
    appendLe(b, track.signature().size(), 2);
    return b + track.signature();
}

/** The format follows from the content, not from the file name. */
std::unique_ptr<Container> detect(Input &in) {
    if (in.size() < MIN_SAMPLE_BYTES) {
        throw BadSample("too small, " + std::to_string(in.size()) + " bytes");
    }
    const std::string start = in.readAt(0, 8);
    if (u32be(start.data()) == Mkv::EBML) {
        return std::make_unique<Mkv>();
    }
    if (start.compare(0, 4, "RIFF") == 0) {
        return std::make_unique<Avi>();
    }
    if (start.compare(4, 4, "ftyp") == 0) {
        return std::make_unique<Mp4>();
    }
    throw BadSample("unsupported: not a MKV, MP4 or AVI file");
}

std::string buildSrs(const std::string &file, int64_t maxBytes, const SampleLimits &limits) {
    Input in(file, limits);
    if (in.size() > std::min(maxBytes, MAX_SAMPLE_BYTES)) {
        throw BadSample("too large, " + std::to_string(in.size()) + " bytes");
    }
    const std::unique_ptr<Container> container = detect(in);
    Output out;
    container->walk(in, out);
    in.checkUnchanged();
    if (!out.hasInsertPoint()) {
        throw BadSample("no media data");
    }
    container->finish(in, out);
    if (out.trackBytes() == 0) {
        throw BadSample("no track data");
    }
    std::vector<std::string> tracks;
    for (const Track &t : out.tracks()) {
        tracks.push_back(trackData(t));
    }
    return out.assemble(container->blocks(fileData(file.substr(file.rfind('/') + 1), in.size(), in.crc()), tracks));
}

} // namespace

SampleResult readSample(const std::string &file, int64_t maxBytes, const SampleLimits &limits) {
    static std::mutex reading;
    std::unique_lock lock(reading, std::try_to_lock);
    if (!lock) {
        return {SampleResult::Busy, "the slave is reading another sample", ""};
    }
    try {
        return {SampleResult::Ok, "", buildSrs(file, maxBytes, limits)};
    } catch (const ChangedSample &e) {
        return {SampleResult::Busy, e.what(), ""};
    } catch (const BadSample &e) {
        return {SampleResult::NoData, e.what(), ""};
    }
}

} // namespace drftpd
