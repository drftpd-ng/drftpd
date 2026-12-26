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
#include "languages.h"

#include "util.h"

#include <map>

namespace drftpd {

namespace {

struct Language {
    const char *code, *code3, *otherCode3, *name;
};

const Language LANGUAGES[] = {
#include "languages.inc"
};

const Language *find(const std::string &text) {
    static const auto known = [] {
        std::map<std::string, const Language *> known;
        for (const Language &language : LANGUAGES) {
            for (const char *name : {language.code, language.code3, language.otherCode3, language.name}) {
                known.emplace(lowerCase(name), &language);
            }
        }
        for (auto [old, code] : {std::pair("iw", "he"), {"in", "id"}, {"ji", "yi"}}) {
            known[old] = known.at(code);
        }
        known.erase("");
        return known;
    }();
    std::string name = lowerCase(trim(text));
    auto language = known.find(name);
    if (language == known.end()) {
        language = known.find(trim(name.substr(0, name.find_first_of("(-_"))));
    }
    return language == known.end() ? nullptr : language->second;
}

} // namespace

std::optional<std::string> languageCode(const std::string &text) {
    const Language *language = find(text);
    return language ? std::optional<std::string>(language->code) : std::nullopt;
}

std::string languageName(const std::string &text) {
    const Language *language = find(text);
    return language ? language->name : trim(text);
}

} // namespace drftpd
