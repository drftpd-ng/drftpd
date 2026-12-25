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

#include "crc32.h"
#include "net.h"

#include <algorithm>
#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <functional>
#include <memory>
#include <optional>
#include <stdexcept>
#include <sys/stat.h>
#include <unistd.h>
#include <zlib.h>

namespace drftpd {

// ---- SFV ----

/** String.strip(): white space of any script at both ends. */
static std::string_view strip(std::string_view s) {
    auto white = [](uint32_t c) {
        return (c >= 9 && c <= 13) || (c >= 0x1C && c <= 0x20) || c == 0x1680
                || (c >= 0x2000 && c <= 0x200A && c != 0x2007) || c == 0x2028 || c == 0x2029 || c == 0x205F
                || c == 0x3000;
    };
    while (!s.empty()) {
        size_t width = 0;
        if (!white(nextCodePoint(s, width))) {
            break;
        }
        s.remove_prefix(width);
    }
    while (!s.empty()) {
        size_t start = s.size() - 1;
        while (start > 0 && s.size() - start < 4 && (s[start] & 0xC0) == 0x80) {
            start--;
        }
        size_t end = start;
        if (!white(nextCodePoint(s, end)) || end != s.size()) {
            break;
        }
        s.remove_suffix(s.size() - start);
    }
    return s;
}

static bool isBlank(char c) {
    return c == ' ' || c == '\t';
}

static bool isHex(std::string_view s) {
    return s.find_first_not_of("0123456789abcdefABCDEF") == std::string_view::npos;
}

struct SfvEntry {
    std::string name;
    int64_t crc;
};

/** The CRC is the last field, so the name may contain spaces. */
static std::optional<SfvEntry> parseSfvLine(std::string_view line) {
    size_t separator = line.find_last_of(" \t");
    if (separator == std::string_view::npos) {
        return std::nullopt;
    }
    std::string_view crc = line.substr(separator + 1), name = line.substr(0, separator);
    while (!name.empty() && strip(name).size() < name.size() && strip(name.substr(name.size() - 1)).empty()) {
        name.remove_suffix(1);
    }
    // Free text can end with a short word that happens to be hexadecimal ("made by abc"), so a name with spaces needs
    // a full CRC. Without spaces, shorter ones (no leading zeros) are accepted.
    if (std::any_of(name.begin(), name.end(), isBlank) && crc.size() != 8) {
        return std::nullopt;
    }
    bool negative = !crc.empty() && crc[0] == '-';
    std::string digits(crc.substr(!crc.empty() && (crc[0] == '-' || crc[0] == '+')));
    if (digits.empty() || !isHex(digits)) {
        return std::nullopt;
    }
    errno = 0;
    long long value = strtoll(((negative ? "-" : "") + digits).c_str(), nullptr, 16);
    if (errno == ERANGE) {
        return std::nullopt;
    }
    return SfvEntry{std::string(name), value};
}

/** Calls use(line, number) for each line that is not empty and not a comment, until it returns false. */
static void forEachSfvLine(std::string_view text, const std::function<bool(std::string_view, int)> &use) {
    for (int number = 1; !text.empty(); number++) {
        size_t end = std::min(text.find_first_of("\r\n"), text.size());
        std::string_view line = text.substr(0, end);
        size_t next = end < text.size() && text[end] == '\r' && end + 1 < text.size() && text[end + 1] == '\n' ? 2 : 1;
        text.remove_prefix(std::min(end + next, text.size()));
        if (line.rfind("\xEF\xBB\xBF", 0) == 0) { // byte order mark
            line.remove_prefix(3);
        }
        line = strip(line);
        if (!line.empty() && line[0] != ';' && !use(line, number)) {
            return;
        }
    }
}

SfvInfo parseSfv(std::string_view text) {
    SfvInfo info;
    forEachSfvLine(text, [&](std::string_view line, int) {
        if (auto entry = parseSfvLine(line)) {
            info.entries[entry->name] = entry->crc;
        }
        return true;
    });
    info.checksum = crc32(0, text.data(), text.size());
    return info;
}

std::string findSfvProblem(std::string_view text) {
    std::string problem;
    std::map<std::string, int64_t, IgnoreCaseLess> entries;
    forEachSfvLine(text, [&](std::string_view line, int number) {
        std::string where = "line " + std::to_string(number);
        auto entry = parseSfvLine(line);
        if (!entry || line.size() < 9 || !isHex(line.substr(line.size() - 8)) || !isBlank(line[line.size() - 9])) {
            problem = where + " is not a file name and a CRC";
        } else if (entry->name.find_first_of("/\\") != std::string::npos) {
            problem = where + " has a path in the file name";
        } else {
            auto [previous, added] = entries.try_emplace(entry->name, entry->crc);
            if (!added && previous->second != entry->crc) {
                problem = where + " has a second CRC for " + entry->name;
            }
        }
        return problem.empty();
    });
    return problem.empty() && entries.empty() ? "no entries" : problem;
}

// ---- zip ----

namespace {

class ZipFile {
public:
    struct Entry {
        std::string name;
        uint16_t flags, method;
        uint32_t crc;
        uint64_t compressed, size, offset;
    };

    explicit ZipFile(const std::string &path) : _fd(open(path.c_str(), O_RDONLY | O_CLOEXEC)) {
        struct stat s;
        if (!_fd || fstat(_fd.get(), &s) != 0) {
            throw std::runtime_error("cannot be opened: " + errnoText(errno));
        }
        _length = uint64_t(s.st_size);
        readDirectory();
    }

    const std::vector<Entry> &entries() const { return _entries; }

    /** Unpacks an entry; throws when its data, size or CRC is wrong. */
    void read(const Entry &e, const std::function<void(const uint8_t *, size_t)> &use) const {
        if (e.flags & 1) {
            throw std::runtime_error("encrypted entry");
        }
        std::string local = part(e.offset, 30);
        if (u32(local, 0) != 0x04034b50) {
            throw std::runtime_error("bad local header");
        }
        uint64_t start = e.offset + 30 + u16(local, 26) + u16(local, 28);
        if (start > _length || e.compressed > _length - start) {
            throw std::runtime_error("entry goes past the end of the file");
        }
        uint64_t unpacked = 0;
        uint32_t crc = 0;
        auto give = [&](const uint8_t *data, size_t n) {
            unpacked += n;
            if (unpacked > e.size) {
                throw std::runtime_error("entry is larger than announced");
            }
            crc = crc32(crc, data, n);
            use(data, n);
        };
        std::vector<uint8_t> in(1 << 16), out(1 << 17);
        uint64_t left = e.compressed;
        auto next = [&] {
            size_t n = size_t(std::min<uint64_t>(left, in.size()));
            readAt(in.data(), n, start + (e.compressed - left));
            left -= n;
            return n;
        };
        if (e.method == 0) {
            while (left) {
                size_t n = next();
                give(in.data(), n);
            }
        } else if (e.method == 8) {
            z_stream z{};
            if (inflateInit2(&z, -MAX_WBITS) != Z_OK) {
                throw std::runtime_error("out of memory");
            }
            std::unique_ptr<z_stream, decltype(&inflateEnd)> guard(&z, inflateEnd);
            int rc = Z_OK;
            while (rc != Z_STREAM_END) {
                if (z.avail_in == 0) {
                    if (!left) {
                        throw std::runtime_error("unexpected end of the packed data");
                    }
                    z.avail_in = uInt(next());
                    z.next_in = in.data();
                }
                z.next_out = out.data();
                z.avail_out = uInt(out.size());
                rc = inflate(&z, Z_NO_FLUSH);
                if (rc != Z_OK && rc != Z_STREAM_END && rc != Z_BUF_ERROR) {
                    throw std::runtime_error("damaged data");
                }
                give(out.data(), out.size() - z.avail_out);
            }
        } else {
            throw std::runtime_error("unsupported compression method " + std::to_string(e.method));
        }
        if (unpacked != e.size || crc != e.crc) {
            throw std::runtime_error("CRC mismatch");
        }
    }

private:
    static uint16_t u16(const std::string &s, size_t i) {
        return uint16_t(uint8_t(s[i]) | uint8_t(s[i + 1]) << 8);
    }
    static uint32_t u32(const std::string &s, size_t i) { return u16(s, i) | uint32_t(u16(s, i + 2)) << 16; }
    static uint64_t u64(const std::string &s, size_t i) { return u32(s, i) | uint64_t(u32(s, i + 4)) << 32; }

    void readAt(void *to, size_t size, uint64_t offset) const {
        for (size_t done = 0; done < size;) {
            ssize_t n = pread(_fd.get(), static_cast<char *>(to) + done, size - done, off_t(offset + done));
            if (n < 0 && errno == EINTR) {
                continue;
            }
            if (n <= 0) {
                throw std::runtime_error("cannot be read");
            }
            done += size_t(n);
        }
    }

    std::string part(uint64_t offset, uint64_t size) const {
        if (offset > _length || size > _length - offset) {
            throw std::runtime_error("damaged zip structure");
        }
        std::string s(size_t(size), '\0');
        readAt(s.data(), s.size(), offset);
        return s;
    }

    void readDirectory() {
        uint64_t tail = std::min<uint64_t>(_length, 22 + 65535);
        std::string end = part(_length - tail, tail);
        size_t at = end.rfind("PK\x05\x06");
        while (at != std::string::npos && (at + 22 > end.size() || at + 22 + u16(end, at + 20) > end.size())) {
            at = at == 0 ? std::string::npos : end.rfind("PK\x05\x06", at - 1);
        }
        if (at == std::string::npos) {
            throw std::runtime_error("not a zip file");
        }
        uint64_t endOffset = _length - tail + at, count = u16(end, at + 10), size = u32(end, at + 12);
        uint64_t offset = u32(end, at + 16);
        if ((count == 0xFFFF || size == 0xFFFFFFFF || offset == 0xFFFFFFFF) && endOffset >= 20) {
            std::string locator = part(endOffset - 20, 20);
            if (u32(locator, 0) == 0x07064b50) {
                std::string end64 = part(u64(locator, 8), 56);
                if (u32(end64, 0) != 0x06064b50) {
                    throw std::runtime_error("damaged zip64 structure");
                }
                count = u64(end64, 32);
                size = u64(end64, 40);
                offset = u64(end64, 48);
                endOffset = u64(locator, 8);
            }
        }
        if (size > endOffset || offset > endOffset - size) {
            throw std::runtime_error("damaged zip structure");
        }
        uint64_t shift = endOffset - size - offset; // data in front of the zip, as in a self-extracting file
        std::string directory = part(offset + shift, size);
        for (size_t p = 0; p + 46 <= directory.size() && u32(directory, p) == 0x02014b50;) {
            size_t nameLength = u16(directory, p + 28), extra = u16(directory, p + 30), comment = u16(directory, p + 32);
            if (nameLength + extra + comment > directory.size() - p - 46) {
                throw std::runtime_error("damaged zip directory");
            }
            Entry e{directory.substr(p + 46, nameLength), u16(directory, p + 8), u16(directory, p + 10),
                    u32(directory, p + 16), u32(directory, p + 20), u32(directory, p + 24), u32(directory, p + 42)};
            readZip64(directory, p + 46 + nameLength, extra, e);
            if (e.offset > _length) {
                throw std::runtime_error("damaged zip directory");
            }
            e.offset += shift;
            _entries.push_back(std::move(e));
            p += 46 + nameLength + extra + comment;
        }
        if (_entries.size() != count) {
            throw std::runtime_error("damaged zip directory");
        }
    }

    static void readZip64(const std::string &s, size_t p, size_t length, Entry &e) {
        size_t end = p + length;
        while (p + 4 <= end) {
            size_t id = u16(s, p), size = u16(s, p + 2);
            p += 4;
            if (size > end - p) {
                return;
            }
            if (id == 1) {
                size_t at = p;
                for (uint64_t *field : {&e.size, &e.compressed, &e.offset}) {
                    if (*field == 0xFFFFFFFF && at + 8 <= p + size) {
                        *field = u64(s, at);
                        at += 8;
                    }
                }
            }
            p += size;
        }
    }

    Fd _fd;
    uint64_t _length = 0;
    std::vector<Entry> _entries;
};

bool isDirectory(const ZipFile::Entry &e) {
    return !e.name.empty() && e.name.back() == '/';
}

bool isDizName(const std::string &name) {
    static constexpr std::string_view diz = "file_id.diz";
    return name.size() >= diz.size() && equalsIgnoreCase(std::string_view(name).substr(name.size() - diz.size()), diz);
}

constexpr uint64_t MAX_DIZ = 1 << 20;

} // namespace

void checkZip(const std::string &file) {
    ZipFile zip(file);
    int files = 0;
    for (const ZipFile::Entry &e : zip.entries()) {
        if (e.flags & 1) {
            throw std::runtime_error("encrypted entry");
        }
        if (isDirectory(e)) {
            continue;
        }
        zip.read(e, [](const uint8_t *, size_t) {});
        files++;
    }
    if (!files) {
        throw std::runtime_error("Zip file empty");
    }
}

DizInfo readDiz(const std::string &file) {
    ZipFile zip(file);
    for (const ZipFile::Entry &e : zip.entries()) {
        if (isDirectory(e) || !isDizName(e.name) || e.size > MAX_DIZ) {
            continue;
        }
        std::string text;
        zip.read(e, [&](const uint8_t *data, size_t n) { text.append(reinterpret_cast<const char *>(data), n); });
        int total = dizTotal(text);
        if (total > 0) {
            return {true, total, base64Mime(text)};
        }
    }
    return {};
}

int dizTotal(std::string_view s) {
    // [X/Y], (X/Y), <X/Y>, :X/Y or X/Y between spaces, where X and Y are digits; o and x may stand for a 0
    auto oneOf = [](const char *set, char c) { return c != 0 && strchr(set, c) != nullptr; };
    auto space = [&](char c) { return oneOf(" \t\n\v\f\r", c); };
    auto digit = [&](char c) { return oneOf("0123456789oOxX", c); };
    for (size_t slash = s.find('/'); slash != std::string_view::npos; slash = s.find('/', slash + 1)) {
        size_t i = slash;
        bool spaced = false; // a space before the number, or between it and the slash, can be the opening one
        if (i > 0 && space(s[i - 1])) {
            i--;
            spaced = true;
        }
        size_t number = i;
        while (i > 0 && (digit(s[i - 1]) || s[i - 1] == '*')) {
            i--;
        }
        spaced = spaced && i == number;
        if (i > 0 && space(s[i - 1])) {
            spaced = true;
        }
        if (!spaced && (i == 0 || !oneOf("[(<:", s[i - 1]))) {
            continue;
        }
        size_t from = slash + 1;
        if (from < s.size() && space(s[from])) {
            from++;
        }
        size_t to = from;
        while (to < s.size() && digit(s[to])) {
            to++;
        }
        if (to == from || oneOf("xX", s[to - 1])) {
            continue;
        }
        size_t close = to;
        if (close >= s.size() || !(space(s[close]) || oneOf("])>", s[close]))) {
            continue;
        }
        std::string digits(s.substr(from, to - from));
        std::replace_if(digits.begin(), digits.end(), [](char c) { return c == 'o' || c == 'O' || c == 'x' || c == 'X'; },
                '0');
        int64_t total = digits.size() > 18 ? INT64_MAX : parseLong(digits);
        return total > INT32_MAX ? 0 : int(total);
    }
    return 0;
}

std::string base64Mime(std::string_view data) {
    static const char *alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    size_t column = 0;
    for (size_t i = 0; i < data.size(); i += 3) {
        if (column == 76) {
            out += "\r\n";
            column = 0;
        }
        uint32_t v = uint32_t(uint8_t(data[i])) << 16;
        v |= i + 1 < data.size() ? uint32_t(uint8_t(data[i + 1])) << 8 : 0;
        v |= i + 2 < data.size() ? uint32_t(uint8_t(data[i + 2])) : 0;
        out += alphabet[v >> 18];
        out += alphabet[v >> 12 & 63];
        out += i + 1 < data.size() ? alphabet[v >> 6 & 63] : '=';
        out += i + 2 < data.size() ? alphabet[v & 63] : '=';
        column += 4;
    }
    return out;
}

} // namespace drftpd
