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

#include <string>
#include <vector>

/** Lines of IRC, and what the user files keep for each bot. */
namespace drftpd {

/** In parts of at most so many bytes, and at spaces where that is possible. Never inside of a character. */
std::vector<std::string> splitText(const std::string &text, size_t mostBytes);
/** One line of at most so many bytes, whatever is in the text. */
std::string oneLine(std::string text, size_t mostBytes);
/** The nick with a number, not longer than the server allows; 0 when that is not known. */
std::string otherNick(const std::string &nick, int number, size_t longest);
/** nick!login@host with the host that the 396 of a server tells; the same mask when it can not be read. */
std::string withHost(const std::string &mask, const std::string &host);

/** "bot|value,bot|value" with one value for each bot, which can have a | itself. Empty when there is none. */
std::string valueOf(const std::string &list, const std::string &bot);
std::string withValue(const std::string &list, const std::string &bot, const std::string &value);

/** UTF-8 or ISO-8859-1, the character sets of IRC. */
class Charset {
public:
    explicit Charset(const std::string &name = ""); // throws std::runtime_error
    std::string encode(const std::string &utf8) const;
    std::string decode(const std::string &bytes) const;

private:
    bool _isLatin1;
};

} // namespace drftpd
