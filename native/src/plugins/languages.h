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

#include <optional>
#include <string>
#include <vector>

/** The languages of audio, which mediainfo tells as "German", "English (US)", "de" or "deu". */
namespace drftpd {

/** The two letters of the language; nothing when it is not known. Looks only at the first part of "en-US". */
std::optional<std::string> languageCode(const std::string &text);
/** The English name; the text itself for an unknown language. */
std::string languageName(const std::string &text);

} // namespace drftpd
