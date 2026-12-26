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

#include <chrono>
#include <cstdint>
#include <map>
#include <string>
#include <string_view>
#include <vector>

namespace drftpd {

// ---- logging: one line per event to a file in logs and stdout ----
enum class LogLevel { Debug, Info, Warn, Error };
void logOpen(const std::string &file, LogLevel level);
void logReopen(); // after logrotate moved the file (SIGHUP)
void logWrite(LogLevel level, const std::string &message);
bool logEnabled(LogLevel level);
inline void logDebug(const std::string &m) { if (logEnabled(LogLevel::Debug)) logWrite(LogLevel::Debug, m); }
inline void logInfo(const std::string &m) { logWrite(LogLevel::Info, m); }
inline void logWarn(const std::string &m) { logWrite(LogLevel::Warn, m); }
inline void logError(const std::string &m) { logWrite(LogLevel::Error, m); }

// ---- text ----
std::string trim(std::string_view s);
std::string join(const std::vector<std::string> &items, const std::string &separator);
bool equalsIgnoreCase(std::string_view a, std::string_view b); // ASCII only
std::vector<std::string> split(std::string_view s, char separator);
std::string replaced(std::string text, const std::string &from, const std::string &to); // every one of them
int64_t parseLong(const std::string &s); // the whole text, throws std::invalid_argument
std::string errnoText(int error);
std::string displayVersion(); // DrFTPD 6.0.0 (commit)

/** Decodes one code point at pos and moves pos on; an invalid byte gives U+FFFD, as Java decodes it. */
uint32_t nextCodePoint(std::string_view s, size_t &pos);
void appendUtf8(std::string &out, uint32_t codePoint);
bool isValidUtf8(std::string_view s);

/** All letters, not only those of ASCII. */
std::string lowerCase(std::string_view text);
/** String.CASE_INSENSITIVE_ORDER of Java: negative, 0 or positive. */
int compareIgnoreCase(std::string_view a, std::string_view b);
struct IgnoreCaseLess {
    using is_transparent = void;
    bool operator()(std::string_view a, std::string_view b) const { return compareIgnoreCase(a, b) < 0; }
};

/** "5GB", "1.5 GiB", "500": the sizes of the .conf files (Bytes.parseBytes). Throws std::invalid_argument. */
int64_t parseBytes(const std::string &s);
/** Milliseconds from "500ms", "10s", "5m" or a plain number of them. Throws std::invalid_argument. */
int64_t parseDuration(const std::string &s);
/** The same, but a plain number is in minutes. */
int64_t parseMinutes(const std::string &s);

// ---- time ----
int64_t nowMillis(); // wall clock, as sent between master and slave
using Clock = std::chrono::steady_clock;

// ---- .conf files: the java.util.Properties format ----
class Properties {
public:
    static Properties parse(std::string_view text);
    static Properties loadFile(const std::string &path);
    /** config/<name>, else config/<name>.dist, below $DRFTPD_CONFIG_PATH when it is set. */
    static Properties loadConfig(const std::string &name);

    const std::string *find(const std::string &key) const;
    std::string get(const std::string &key, const std::string &fallback) const;
    std::string require(const std::string &key) const; // throws std::runtime_error when missing
    std::vector<std::string> list(const std::string &prefix) const; // prefix.1, prefix.2, ...
    bool isTrue(const std::string &key, bool fallback) const;
    void set(const std::string &key, const std::string &value) { _values[key] = value; }
    const std::map<std::string, std::string> &all() const { return _values; }
    const std::string &name() const { return _name; }

private:
    std::string _name = "the configuration"; // slave.conf or master.conf, for messages
    std::map<std::string, std::string> _values;
};

} // namespace drftpd
