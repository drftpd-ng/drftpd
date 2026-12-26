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
#include "util.h"

#include "version.h"

#include <atomic>
#include <cctype>
#include <cerrno>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <fstream>
#include <mutex>
#include <sstream>
#include <stdexcept>
#include <system_error>

namespace drftpd {

// ---- logging ----

static std::mutex logMutex;
static FILE *logFile = nullptr;
static std::string logPath;
static std::atomic<LogLevel> logLevel{LogLevel::Info};
static std::atomic<bool> logReopenWanted{false};

void logOpen(const std::string &file, LogLevel level) {
    std::lock_guard lock(logMutex);
    logLevel = level;
    logPath = file;
    if (logFile) {
        fclose(logFile);
    }
    logFile = file.empty() ? nullptr : fopen(file.c_str(), "ae");
}

void logReopen() {
    logReopenWanted = true; // only a flag: called from a signal handler
}

bool logEnabled(LogLevel level) {
    return level >= logLevel.load(std::memory_order_relaxed);
}

void logWrite(LogLevel level, const std::string &message) {
    if (!logEnabled(level)) {
        return;
    }
    static const char *names[] = {"DEBUG", "INFO ", "WARN ", "ERROR"};
    timespec ts{};
    clock_gettime(CLOCK_REALTIME, &ts);
    tm local{};
    localtime_r(&ts.tv_sec, &local);
    char stamp[48];
    size_t n = strftime(stamp, sizeof stamp, "%Y-%m-%d %H:%M:%S", &local);
    snprintf(stamp + n, sizeof stamp - n, ",%03d", int(ts.tv_nsec / 1000000));
    std::string line = std::string(stamp) + " " + names[int(level)] + " ";
    for (char c : message) { // file names and peers must not be able to start a line of their own
        line += (static_cast<unsigned char>(c) < 0x20 || c == 0x7f) ? '?' : c;
    }
    line += '\n';
    std::lock_guard lock(logMutex);
    if (logReopenWanted.exchange(false) && !logPath.empty()) {
        if (logFile) {
            fclose(logFile);
        }
        logFile = fopen(logPath.c_str(), "ae");
    }
    for (FILE *f : {logFile, stdout}) {
        if (f) {
            fwrite(line.data(), 1, line.size(), f);
            fflush(f);
        }
    }
}

// ---- text ----

static bool isSpace(char c) {
    return static_cast<unsigned char>(c) <= ' '; // String.trim()
}

std::string trim(std::string_view s) {
    while (!s.empty() && isSpace(s.front())) {
        s.remove_prefix(1);
    }
    while (!s.empty() && isSpace(s.back())) {
        s.remove_suffix(1);
    }
    return std::string(s);
}

bool equalsIgnoreCase(std::string_view a, std::string_view b) {
    if (a.size() != b.size()) {
        return false;
    }
    for (size_t i = 0; i < a.size(); i++) {
        if (tolower(static_cast<unsigned char>(a[i])) != tolower(static_cast<unsigned char>(b[i]))) {
            return false;
        }
    }
    return true;
}

std::vector<std::string> split(std::string_view s, char separator) {
    std::vector<std::string> parts;
    size_t start = 0;
    for (;;) {
        size_t end = s.find(separator, start);
        if (end == std::string_view::npos) {
            parts.emplace_back(s.substr(start));
            return parts;
        }
        parts.emplace_back(s.substr(start, end - start));
        start = end + 1;
    }
}

std::string replaced(std::string text, const std::string &from, const std::string &to) {
    for (size_t pos = 0; (pos = text.find(from, pos)) != std::string::npos; pos += to.size()) {
        text.replace(pos, from.size(), to);
    }
    return text;
}

int64_t parseLong(const std::string &s) {
    size_t digits = !s.empty() && (s[0] == '-' || s[0] == '+') ? 1 : 0;
    if (s.size() == digits || s.find_first_not_of("0123456789", digits) != std::string::npos) {
        throw std::invalid_argument("Not a number: '" + s + "'");
    }
    errno = 0;
    long long value = strtoll(s.c_str(), nullptr, 10);
    if (errno == ERANGE) {
        throw std::invalid_argument("Number out of range: '" + s + "'");
    }
    return value;
}

std::string displayVersion() {
    return std::string("DrFTPD ") + DRFTPD_VERSION + (*DRFTPD_COMMIT ? " (" DRFTPD_COMMIT ")" : "");
}

std::string errnoText(int error) {
    return std::generic_category().message(error);
}

uint32_t nextCodePoint(std::string_view s, size_t &pos) {
    auto byte = [&](size_t i) { return static_cast<unsigned char>(s[i]); };
    unsigned char c = byte(pos);
    if (c < 0x80) {
        pos++;
        return c;
    }
    int more = c >= 0xC2 && c <= 0xDF ? 1 : (c & 0xF0) == 0xE0 ? 2 : c >= 0xF0 && c <= 0xF4 ? 3 : 0;
    uint32_t cp = more == 1 ? c & 0x1F : more == 2 ? c & 0x0F : c & 0x07;
    bool ok = more > 0 && pos + more < s.size();
    for (int i = 1; ok && i <= more; i++) {
        unsigned char next = byte(pos + i);
        if ((next & 0xC0) != 0x80) {
            ok = false;
        }
        cp = cp << 6 | (next & 0x3F);
    }
    if (ok && ((more == 2 && (cp < 0x800 || (cp >= 0xD800 && cp <= 0xDFFF)))
            || (more == 3 && (cp < 0x10000 || cp > 0x10FFFF)))) {
        ok = false;
    }
    if (!ok) {
        pos++;
        return 0xFFFD;
    }
    pos += more + 1;
    return cp;
}

void appendUtf8(std::string &out, uint32_t cp) {
    if (cp < 0x80) {
        out += char(cp);
    } else if (cp < 0x800) {
        out += char(0xC0 | cp >> 6);
        out += char(0x80 | (cp & 0x3F));
    } else if (cp < 0x10000) {
        out += char(0xE0 | cp >> 12);
        out += char(0x80 | (cp >> 6 & 0x3F));
        out += char(0x80 | (cp & 0x3F));
    } else {
        out += char(0xF0 | cp >> 18);
        out += char(0x80 | (cp >> 12 & 0x3F));
        out += char(0x80 | (cp >> 6 & 0x3F));
        out += char(0x80 | (cp & 0x3F));
    }
}

bool isValidUtf8(std::string_view s) {
    for (size_t pos = 0; pos < s.size();) {
        size_t start = pos;
        if (nextCodePoint(s, pos) == 0xFFFD && pos - start == 1) {
            return false;
        }
    }
    return true;
}

namespace {
struct CaseRange {
    uint32_t first, last;
    uint32_t step;
    int32_t delta;
};
const CaseRange CASE_RANGES[] = {
#include "casetable.inc"
};
} // namespace

static uint32_t foldCase(uint32_t c) {
    if (c < 0x80) {
        return c >= 'A' && c <= 'Z' ? c + 32 : c;
    }
    size_t low = 0, high = std::size(CASE_RANGES);
    while (low < high) {
        size_t mid = (low + high) / 2;
        const CaseRange &r = CASE_RANGES[mid];
        if (c < r.first) {
            high = mid;
        } else if (c > r.last) {
            low = mid + 1;
        } else {
            return (c - r.first) % r.step == 0 ? c + r.delta : c;
        }
    }
    return c;
}

std::string join(const std::vector<std::string> &items, const std::string &separator) {
    std::string text;
    for (const std::string &item : items) {
        text += (&item == &items.front() ? "" : separator) + item;
    }
    return text;
}

std::string lowerCase(std::string_view text) {
    std::string result;
    for (size_t pos = 0; pos < text.size();) {
        appendUtf8(result, foldCase(nextCodePoint(text, pos)));
    }
    return result;
}

int compareIgnoreCase(std::string_view a, std::string_view b) {
    size_t i = 0, j = 0;
    while (i < a.size() && j < b.size()) {
        uint32_t x = foldCase(nextCodePoint(a, i)), y = foldCase(nextCodePoint(b, j));
        if (x != y) {
            return x < y ? -1 : 1;
        }
    }
    return i < a.size() ? 1 : j < b.size() ? -1 : 0;
}

int64_t parseBytes(const std::string &text) {
    std::string s = trim(text);
    const char *start = s.c_str();
    char *end = nullptr;
    // strtold also takes "inf", "nan" and hex: only digits, sign, point and exponent are allowed before the unit
    size_t number = s.find_first_not_of("+-.0123456789");
    if (number != std::string::npos && (s[number] == 'e' || s[number] == 'E') && number + 1 < s.size()
            && (isdigit(static_cast<unsigned char>(s[number + 1])) || s[number + 1] == '+' || s[number + 1] == '-')) {
        number = s.find_first_not_of("0123456789", number + 2);
    }
    std::string digits = s.substr(0, number);
    long double value = strtold(digits.c_str(), &end);
    if (digits.empty() || end != digits.c_str() + digits.size()) {
        throw std::invalid_argument("Invalid size '" + text + "', expected a number with an optional unit such as "
                "500, 1.5G or 10 MiB");
    }
    std::string unit = trim(std::string_view(start + digits.size()));
    for (char &c : unit) {
        c = char(toupper(static_cast<unsigned char>(c)));
    }
    if (!unit.empty() && unit.back() == 'B') {
        unit.pop_back();
    }
    if (!unit.empty() && unit != "I") {
        size_t power = std::string("KMGTPE").find(unit[0]);
        bool binary = unit.size() == 2 && unit[1] == 'I';
        if (power == std::string::npos || (unit.size() > 1 && !binary)) {
            throw std::invalid_argument("Invalid size '" + text + "': unknown unit");
        }
        value *= powl(binary ? 1024.0L : 1000.0L, power + 1);
    }
    value = floorl(value + 0.5L);
    if (value >= 9223372036854775807.0L) {
        return INT64_MAX;
    }
    return value <= -9223372036854775808.0L ? INT64_MIN : int64_t(value);
}

int64_t parseMinutes(const std::string &text) {
    bool isPlain = std::all_of(text.begin(), text.end(), [](char c) { return c >= '0' && c <= '9'; });
    return parseDuration(text) * (isPlain ? 60000 : 1);
}

int64_t parseDuration(const std::string &text) {
    size_t unit = std::min(text.find_first_not_of("+-0123456789"), text.size());
    int64_t value = parseLong(text.substr(0, unit));
    std::string name = text.substr(unit);
    for (auto [suffix, factor] : {std::pair("", 1), {"ms", 1}, {"s", 1000}, {"m", 60000}}) {
        if (equalsIgnoreCase(name, suffix)) {
            return value * factor;
        }
    }
    throw std::invalid_argument("Invalid time: " + text);
}

int64_t nowMillis() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::system_clock::now().time_since_epoch()).count();
}

// ---- .conf files ----

Properties Properties::parse(std::string_view text) {
    Properties p;
    size_t pos = 0;
    auto blank = [](char c) { return c == ' ' || c == '\t' || c == '\f'; };
    while (pos < text.size()) {
        // one logical line: a line that ends in an odd number of backslashes goes on with the next one
        std::string line;
        bool first = true;
        for (;;) {
            while (pos < text.size() && blank(text[pos])) {
                pos++;
            }
            size_t end = text.find_first_of("\r\n", pos);
            end = end == std::string_view::npos ? text.size() : end;
            std::string_view part = text.substr(pos, end - pos);
            pos = end;
            if (pos < text.size()) {
                pos += text[pos] == '\r' && pos + 1 < text.size() && text[pos + 1] == '\n' ? 2 : 1;
            }
            if (first && (part.empty() || part[0] == '#' || part[0] == '!')) {
                break;
            }
            first = false;
            size_t slashes = 0;
            while (slashes < part.size() && part[part.size() - 1 - slashes] == '\\') {
                slashes++;
            }
            if (slashes % 2 == 1) {
                line += part.substr(0, part.size() - 1);
                if (pos < text.size()) {
                    continue;
                }
            } else {
                line += part;
            }
            break;
        }
        if (line.empty()) {
            continue;
        }
        std::string key, value;
        size_t i = 0;
        auto unescaped = [&](std::string &out) {
            char c = line[i++];
            if (c != '\\' || i >= line.size()) {
                out += c;
                return;
            }
            c = line[i++];
            switch (c) {
                case 't': out += '\t'; break;
                case 'n': out += '\n'; break;
                case 'r': out += '\r'; break;
                case 'f': out += '\f'; break;
                case 'u': {
                    std::string hex = line.substr(i, 4);
                    if (hex.size() != 4 || hex.find_first_not_of("0123456789abcdefABCDEF") != std::string::npos) {
                        throw std::runtime_error("Malformed \\uxxxx in a .conf file");
                    }
                    appendUtf8(out, uint32_t(std::stoul(hex, nullptr, 16)));
                    i += 4;
                    break;
                }
                default: out += c;
            }
        };
        while (i < line.size() && line[i] != '=' && line[i] != ':' && !blank(line[i])) {
            unescaped(key);
        }
        while (i < line.size() && blank(line[i])) {
            i++;
        }
        if (i < line.size() && (line[i] == '=' || line[i] == ':')) {
            i++;
            while (i < line.size() && blank(line[i])) {
                i++;
            }
        }
        while (i < line.size()) {
            unescaped(value);
        }
        p._values[key] = value;
    }
    return p;
}

Properties Properties::loadFile(const std::string &path) {
    std::ifstream in(path, std::ios::binary);
    if (!in) {
        throw std::runtime_error("Cannot read " + path + ": " + errnoText(errno));
    }
    std::ostringstream text;
    text << in.rdbuf();
    return parse(text.str());
}

Properties Properties::loadConfig(const std::string &name) {
    const char *base = getenv("DRFTPD_CONFIG_PATH");
    std::string path = (base ? std::string(base) + "/" : std::string()) + "config/" + name;
    for (const std::string &file : {path, path + ".dist"}) {
        if (std::ifstream(file)) {
            Properties p = loadFile(file);
            p._name = name;
            return p;
        }
    }
    throw std::runtime_error("Can't find config file " + path + " or " + path + ".dist");
}

const std::string *Properties::find(const std::string &key) const {
    auto it = _values.find(key);
    return it == _values.end() ? nullptr : &it->second;
}

std::string Properties::get(const std::string &key, const std::string &fallback) const {
    const std::string *value = find(key);
    return value ? *value : fallback;
}

std::string Properties::require(const std::string &key) const {
    const std::string *value = find(key);
    if (!value) {
        throw std::runtime_error("Error getting setting " + key);
    }
    return *value;
}

std::vector<std::string> Properties::list(const std::string &prefix) const {
    std::vector<std::string> values;
    while (const std::string *value = find(prefix + "." + std::to_string(values.size() + 1))) {
        values.push_back(*value);
    }
    return values;
}

bool Properties::isTrue(const std::string &key, bool fallback) const {
    const std::string *value = find(key);
    return value ? equalsIgnoreCase(trim(*value), "true") : fallback;
}

} // namespace drftpd
