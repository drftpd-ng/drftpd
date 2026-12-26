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

#include "messages.h"
#include "net.h"
#include "util.h"

#include <cstdio>

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

/*
 * RAR volumes, written from the RAR technical notes 3.00 and 4.00 and the SRR file format description 0.2 (sections
 * IX to XI). A block starts with HEAD_CRC 2, HEAD_TYPE 1, HEAD_FLAGS 2 and HEAD_SIZE 2; ADD_SIZE 4 follows when
 * HEAD_FLAGS has 0x8000. The SRR file keeps
 *  - the header only of file blocks, old subblocks and old recovery records, and of the recovery record subblock;
 *  - other blocks whole;
 *  - what follows the end of archive block, in an SRR padding block.
 */
namespace drftpd {

namespace {

constexpr int64_t MAX_BLOCKS_BYTES = 1 << 20; // for one volume
constexpr int MAX_BLOCKS = 100000;
constexpr int64_t MAX_PADDING = 64 << 10;

const std::string RAR4_MARKER("Rar!\x1a\x07\x00", 7);
const std::string RAR5_MARKER("Rar!\x1a\x07\x01\x00", 8);

enum BlockType { MARKER = 0x72, MAIN = 0x73, FILE_HEADER = 0x74, OLD_SUB = 0x77, OLD_RECOVERY = 0x78, SUB = 0x7a,
    END = 0x7b };
constexpr int LONG_BLOCK = 0x8000, LARGE = 0x0100, ENCRYPTED_HEADERS = 0x0080;
constexpr int BASE_HEAD = 7;
constexpr int FILE_HEAD = 32; // up to ATTR, without HIGH_PACK_SIZE, HIGH_UNP_SIZE and the name

int u16(const std::string &b, size_t at) {
    return uint8_t(b[at]) | uint8_t(b[at + 1]) << 8;
}

int64_t u32(const std::string &b, size_t at) {
    return u16(b, at) | int64_t(u16(b, at + 2)) << 16;
}

class Volume {
public:
    explicit Volume(const std::string &file)
        : _name(file.substr(file.rfind('/') + 1)), _fd(open(file.c_str(), O_RDONLY | O_CLOEXEC)) {
        struct stat s{};
        if (!_fd || fstat(_fd.get(), &s) != 0) {
            throw SlaveError(ErrorKind::IO, "Unable to read " + file + ": " + errnoText(errno));
        }
        _size = s.st_size;
    }

    const std::string &name() const { return _name; }
    int64_t size() const { return _size; }

    std::string read(int64_t position, size_t length) const {
        std::string data(length, '\0');
        for (size_t done = 0; done < length;) {
            const ssize_t n = pread(_fd.get(), data.data() + done, length - done, off_t(position + int64_t(done)));
            if (n < 0 && errno == EINTR) {
                continue;
            }
            if (n <= 0) {
                fail(n < 0 ? errnoText(errno) : "unexpected end of file at offset "
                        + std::to_string(position + int64_t(done)));
            }
            done += size_t(n);
        }
        return data;
    }

    [[noreturn]] void fail(const std::string &problem) const {
        throw SlaveError(ErrorKind::IO, _name + ": " + problem);
    }

private:
    std::string _name;
    Fd _fd;
    int64_t _size = 0;
};

/** A subblock looks like a file header, with its type as the name. */
bool isRecoverySubBlock(const Volume &volume, const std::string &header, int fixed, const std::string &at) {
    const size_t nameSize = size_t(u16(header, 26));
    if (size_t(fixed) + nameSize > header.size()) {
        volume.fail("subblock name" + at + " runs past its header");
    }
    return header.compare(size_t(fixed), nameSize, "RR") == 0;
}

} // namespace

RarHeaders readRarHeaders(const std::string &file) {
    const Volume volume(file);
    RarHeaders result;
    result.name = volume.name();
    const int64_t size = result.size = volume.size();
    const std::string signature = volume.read(0, size_t(std::min<int64_t>(size, int64_t(RAR5_MARKER.size()))));
    if (signature.rfind(RAR4_MARKER, 0) != 0) {
        result.status = signature == RAR5_MARKER ? RarHeaders::Rar5 : RarHeaders::NotRar;
        return result;
    }
    std::string &out = result.blocks;
    auto checkRoom = [&](int64_t more) {
        if (more > MAX_BLOCKS_BYTES - int64_t(out.size())) {
            volume.fail("SRR data for this volume above " + std::to_string(MAX_BLOCKS_BYTES) + " bytes");
        }
    };
    out = RAR4_MARKER;
    int64_t pos = int64_t(RAR4_MARKER.size());
    for (int blocks = 2; pos < size; ++blocks) {
        const std::string at = " at offset " + std::to_string(pos);
        const int64_t left = size - pos;
        if (blocks > MAX_BLOCKS) {
            volume.fail("more than " + std::to_string(MAX_BLOCKS) + " blocks");
        }
        if (left < BASE_HEAD) {
            volume.fail("truncated block header" + at);
        }
        const std::string base = volume.read(pos, BASE_HEAD);
        const int type = uint8_t(base[2]), flags = u16(base, 3), headSize = u16(base, 5);
        if (type < MARKER || type > END) {
            char hex[8];
            snprintf(hex, sizeof hex, "0x%x", unsigned(type));
            volume.fail("unknown block type " + std::string(hex) + at);
        }
        if (type == MARKER) {
            volume.fail("marker block" + at);
        }
        if (headSize < BASE_HEAD) {
            volume.fail("block header size " + std::to_string(headSize) + at);
        }
        if (headSize > left) {
            volume.fail("truncated block" + at);
        }
        const std::string header = volume.read(pos, size_t(headSize));
        if (type == MAIN && (flags & ENCRYPTED_HEADERS)) {
            volume.fail("encrypted headers are not supported");
        }
        uint64_t added = 0;
        if (flags & LONG_BLOCK) {
            if (headSize < BASE_HEAD + 4) {
                volume.fail("block" + at + " too short for ADD_SIZE");
            }
            added = uint64_t(u32(header, 7));
        }
        const int fixed = FILE_HEAD + (flags & LARGE ? 8 : 0);
        if (type == FILE_HEADER || type == SUB) {
            if (headSize < fixed) {
                volume.fail("file header" + at + " too short");
            }
            if (flags & LARGE) {
                added |= uint64_t(u32(header, 32)) << 32;
            }
        }
        const bool recovery = type == OLD_RECOVERY
                || (type == SUB && isRecoverySubBlock(volume, header, fixed, at));
        const bool keepData = type != FILE_HEADER && type != OLD_SUB && !recovery;
        result.recoveryRemoved = result.recoveryRemoved || (recovery && added > 0);
        if (added > uint64_t(left - headSize)) {
            volume.fail("block data" + at + " runs past the end of the file");
        }
        checkRoom(headSize + (keepData ? int64_t(added) : 0));
        out += header;
        if (keepData) {
            out += volume.read(pos + headSize, size_t(added));
        }
        pos += headSize + int64_t(added);
        if (type == END) {
            break;
        }
    }
    if (const int64_t padding = size - pos; padding > 0) {
        if (padding > MAX_PADDING) {
            volume.fail(std::to_string(padding) + " bytes after the end of archive block");
        }
        checkRoom(11 + padding);
        out.append("\x6c\x6c\x6c\x00\x80\x0b\x00", 7); // type three times, flags 0x8000, header size 11
        for (int shift = 0; shift < 32; shift += 8) {
            out += char(padding >> shift);
        }
        out += volume.read(pos, size_t(padding));
    }
    return result;
}

} // namespace drftpd
