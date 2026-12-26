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
#include "plaintext.h"

#include "util.h"

#include <algorithm>
#include <iterator>
#include <map>

namespace drftpd {

namespace {

struct Accent {
    uint32_t codePoint;
    char letter;
};
constexpr Accent ACCENTS[] = { // sorted
#include "accents.inc"
};

bool isCombining(uint32_t c) {
    return (c >= 0x300 && c <= 0x36F) || (c >= 0x1AB0 && c <= 0x1AFF) || (c >= 0x1DC0 && c <= 0x1DFF)
            || (c >= 0x20D0 && c <= 0x20FF) || (c >= 0xFE20 && c <= 0xFE2F);
}

/** The character that &name; stands for; 0 for none. */
uint32_t entity(const std::string &name) {
    static const std::map<std::string, uint32_t> NAMED{
#include "htmlentities.inc"
    };
    if (name.size() > 1 && name[0] == '#') {
        bool isHex = name[1] == 'x' || name[1] == 'X';
        std::string digits = name.substr(isHex ? 2 : 1);
        bool isNumber = !digits.empty() && digits.size() < 8
                && digits.find_first_not_of(isHex ? "0123456789abcdefABCDEF" : "0123456789") == std::string::npos;
        unsigned long c = isNumber ? std::stoul(digits, nullptr, isHex ? 16 : 10) : 0;
        return c < 0x110000 && !(c >= 0xD800 && c < 0xE000) ? uint32_t(c) : 0;
    }
    auto named = NAMED.find(name);
    return named == NAMED.end() ? 0 : named->second;
}

} // namespace

std::string withoutEntities(const std::string &html) {
    std::string text;
    for (size_t pos = 0; pos < html.size();) {
        size_t end = html[pos] == '&' ? html.find(';', pos) : std::string::npos;
        uint32_t c = end == std::string::npos || end - pos > 10 ? 0 : entity(html.substr(pos + 1, end - pos - 1));
        if (c != 0) {
            appendUtf8(text, c);
            pos = end + 1;
        } else {
            text += html[pos++];
        }
    }
    return text;
}

std::string withoutAccents(std::string_view text, const std::string &replacement) {
    std::string result;
    for (size_t pos = 0; pos < text.size();) {
        uint32_t c = nextCodePoint(text, pos);
        if (c < 0x80) {
            result += char(c);
            continue;
        }
        const Accent *known = std::lower_bound(std::begin(ACCENTS), std::end(ACCENTS), c,
                                               [](const Accent &a, uint32_t c) { return a.codePoint < c; });
        if (known != std::end(ACCENTS) && known->codePoint == c) {
            result += known->letter;
        } else if (!isCombining(c)) {
            result += replacement;
        }
    }
    return result;
}

std::string textOfHtml(const std::string &html) {
    std::string text = withoutAccents(withoutEntities(replaced(html, "\n", "")));
    for (size_t start = 0; (start = text.find('<', start)) != std::string::npos;) {
        size_t end = text.find('>', start);
        if (end == std::string::npos) {
            break;
        }
        text.erase(start, end + 1 - start);
    }
    return trim(text);
}

} // namespace drftpd
