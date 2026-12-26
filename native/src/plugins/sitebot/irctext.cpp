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
#include "irctext.h"

#include <algorithm>
#include <stdexcept>

namespace drftpd {

/** The most bytes from start on that do not cut a character. */
static size_t cutLength(const std::string &text, size_t start, size_t most) {
    if (text.size() - start <= most) {
        return text.size() - start;
    }
    size_t length = most;
    while (length && (uint8_t(text[start + length]) & 0xC0) == 0x80) {
        length--;
    }
    return length ? length : most;
}

std::vector<std::string> splitText(const std::string &text, size_t mostBytes) {
    mostBytes = std::max<size_t>(mostBytes, 4);
    std::vector<std::string> lines;
    size_t start = 0;
    while (text.size() - start > mostBytes) {
        size_t length = cutLength(text, start, mostBytes);
        size_t space = text.rfind(' ', start + length);
        if (space != std::string::npos && space > start) {
            lines.push_back(text.substr(start, space - start));
            start = space + 1;
        } else {
            lines.push_back(text.substr(start, length));
            start += length;
        }
    }
    lines.push_back(text.substr(start));
    return lines;
}

std::string oneLine(std::string text, size_t mostBytes) {
    std::erase(text, '\0');
    std::replace_if(text.begin(), text.end(), [](char c) { return c == '\r' || c == '\n'; }, ' ');
    text.resize(cutLength(text, 0, mostBytes));
    return text;
}

std::string otherNick(const std::string &nick, int number, size_t longest) {
    std::string end = std::to_string(number);
    if (longest && nick.size() + end.size() > longest) {
        return nick.substr(0, longest > end.size() ? longest - end.size() : 1) + end;
    }
    return nick + end;
}

std::string withHost(const std::string &mask, const std::string &host) {
    size_t at = mask.find('@');
    if (at == std::string::npos || host.empty() || host[0] == ':') {
        return mask;
    }
    return mask.substr(0, host.find('@') == std::string::npos ? at + 1 : mask.find('!') + 1) + host;
}

// ---- user files ----

std::string valueOf(const std::string &list, const std::string &bot) {
    for (const std::string &item : split(list, ',')) {
        if (item.size() > bot.size() && item[bot.size()] == '|' && item.compare(0, bot.size(), bot) == 0) {
            return item.substr(bot.size() + 1);
        }
    }
    return "";
}

std::string withValue(const std::string &list, const std::string &bot, const std::string &value) {
    std::vector<std::string> items;
    bool isNew = true;
    for (const std::string &item : split(list, ',')) {
        bool isOfBot = item.compare(0, bot.size() + 1, bot + "|") == 0;
        if (isOfBot && isNew) {
            items.push_back(bot + "|" + value);
            isNew = false;
        } else if (!isOfBot && !item.empty()) {
            items.push_back(item);
        }
    }
    if (isNew) {
        items.push_back(bot + "|" + value);
    }
    return join(items, ",");
}

// ---- character sets ----

Charset::Charset(const std::string &name) {
    auto isOneOf = [&](std::initializer_list<const char *> names) {
        return std::any_of(names.begin(), names.end(), [&](const char *n) { return equalsIgnoreCase(name, n); });
    };
    _isLatin1 = isOneOf({"ISO-8859-1", "ISO8859-1", "ISO8859_1", "Latin1", "windows-1252", "Cp1252"});
    if (!_isLatin1 && !name.empty() && !isOneOf({"UTF-8", "UTF8", "US-ASCII", "ASCII"})) {
        throw std::runtime_error("charset in irc.conf is " + name + ", but the bot knows UTF-8 and ISO-8859-1 only");
    }
}

std::string Charset::encode(const std::string &utf8) const {
    if (!_isLatin1) {
        return utf8;
    }
    std::string bytes;
    for (size_t pos = 0; pos < utf8.size();) {
        uint32_t c = nextCodePoint(utf8, pos);
        bytes += c < 256 ? char(c) : '?';
    }
    return bytes;
}

std::string Charset::decode(const std::string &bytes) const {
    std::string text;
    for (size_t pos = 0; pos < bytes.size();) {
        appendUtf8(text, _isLatin1 ? uint8_t(bytes[pos++]) : nextCodePoint(bytes, pos));
    }
    return text;
}

} // namespace drftpd
