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

#include "util.h"

#include <map>
#include <string>

/** What users read: numbers, times and the texts of the theme files. */
namespace drftpd {

std::string formatBytes(int64_t bytes);     // 1.5GB
std::string formatDuration(int64_t millis); // "4m 12s", " 2h 31m" and so on
std::string formatChecksum(int64_t checksum);
/** With one digit at least after the point, and as few as tell the float from others: 3.0, 0.125 */
std::string formatFloat(float value);
/** In the time zone of the site, or in UTC; as for strftime. */
std::string formatTime(int64_t millis, const char *format, bool utc = false);
std::string formatDate(int64_t millis); // Thu Dec 25 22:01:04 UTC 2025
/** From yyyy-MM-dd; throws std::invalid_argument. */
int64_t parseDate(const std::string &text);

/** The values for the ${...} of a text. */
using Values = std::map<std::string, std::string>;
/** Replaces ${name}, ${name,10} (aligned to the right), ${name,-10} and ${name,5.8} (at most 8 characters). */
std::string fillTemplate(const std::string &text, const Values &values);

/** The *.theme files of a directory; *.theme.default has what is not in them. */
class Theme {
public:
    Theme() = default;
    explicit Theme(const std::string &directory); // config/themes/ftp

    bool has(const std::string &key) const { return _texts.count(key) > 0; }
    std::string text(const std::string &key) const;
    std::string format(const std::string &key, const Values &values) const { return fillTemplate(text(key), values); }

private:
    std::map<std::string, std::string> _texts;
};

/** config/<name>, below $DRFTPD_CONFIG_PATH when it is set. */
std::string configPath(const std::string &name);
std::string loadConfigFile(const std::string &name); // or its .dist; throws std::runtime_error
/** A file of config/themes/text, or its .dist. Throws std::runtime_error. */
std::string loadText(const std::string &name);

} // namespace drftpd
