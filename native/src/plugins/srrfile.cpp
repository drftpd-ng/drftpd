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

#include "srrfile.h"

#include "passwords.h"
#include "pattern.h"
#include "util.h"

#include <algorithm>
#include <map>
#include <stdexcept>

namespace drftpd {

namespace {

constexpr size_t MOST = 64 << 20; // bytes of an SRR file

std::string littleEndian(uint64_t value, int bytes) {
    std::string text;
    for (int i = 0; i < bytes; i++) {
        text += char(value >> (8 * i));
    }
    return text;
}

/** Which archive a volume belongs to, and its place in it. */
std::optional<std::pair<std::string, long>> placeOf(const std::string &name) {
    static const Pattern PART("(?i)(.*)\\.part([0-9]{1,9})\\.rar"), FIRST("(?i)(.*)\\.rar"),
            NEXT("(?i)(.*)\\.([r-z])([0-9]{2})"), NUMBERED("(.*)\\.([0-9]{3})");
    if (auto groups = PART.groups(name)) {
        return std::pair("part:" + lowerCase((*groups)[1]), std::stol((*groups)[2]));
    }
    if (auto groups = FIRST.groups(name)) {
        return std::pair("old:" + lowerCase((*groups)[1]), -1L);
    }
    if (auto groups = NEXT.groups(name)) {
        long letter = lowerCase((*groups)[2])[0] - 'r';
        return std::pair("old:" + lowerCase((*groups)[1]), letter * 100 + std::stol((*groups)[3]));
    }
    if (auto groups = NUMBERED.groups(name)) {
        return std::pair("num:" + lowerCase((*groups)[1]), std::stol((*groups)[2]));
    }
    return std::nullopt;
}

/** A name that every file system takes; what one of them does not is %XX. */
std::string encoded(const std::string &name) {
    static const Pattern RESERVED("(?i)(CON|PRN|AUX|NUL|(COM|LPT)([0-9]|¹|²|³))(\\..*)?");
    if (name.empty() || name == "." || name == "..") {
        throw std::runtime_error("refused path segment: \"" + name + "\"");
    }
    bool isReserved = RESERVED.matches(name);
    std::string text;
    for (size_t i = 0; i < name.size(); i++) {
        uint8_t c = uint8_t(name[i]);
        bool isLast = i + 1 == name.size();
        if (c < 0x20 || c == 0x7f || std::string_view("%<>:\"/\\|?*").find(char(c)) != std::string_view::npos
                || (i == 0 && isReserved) || (isLast && (c == '.' || c == ' '))) {
            static const char HEX[] = "0123456789ABCDEF";
            text += {'%', HEX[c >> 4], HEX[c & 15]};
        } else {
            text += char(c);
        }
    }
    return text;
}

} // namespace

// ---- the format: blocks as in a RAR file, with a type of their own instead of a checksum ----

SrrWriter::SrrWriter(const std::string &appName) {
    add(0x69, 0x0001, appName, nullptr, "");
}

void SrrWriter::addFile(const std::string &name, const std::string &data) {
    std::string size = littleEndian(data.size(), 4);
    add(0x6a, 0x8000, name, &size, data);
}

void SrrWriter::addVolume(const std::string &name, const std::string &blocks, bool recoveryRemoved) {
    add(0x71, recoveryRemoved ? 0x0001 : 0, name, nullptr, blocks);
}

void SrrWriter::add(uint8_t type, uint16_t flags, const std::string &name, const std::string *size,
                    const std::string &data) {
    size_t headerSize = 7 + (size ? size->size() : 0) + 2 + name.size();
    if (headerSize > 0xffff) {
        throw std::runtime_error("Name too long for an SRR block: " + name);
    }
    if (headerSize + data.size() > MOST - std::min(MOST, _out.size())) {
        throw std::runtime_error("SRR file above " + std::to_string(MOST) + " bytes");
    }
    _out += std::string(3, char(type)) + littleEndian(flags, 2) + littleEndian(headerSize, 2) + (size ? *size : "")
            + littleEndian(name.size(), 2) + name + data;
}

// ---- the volumes ----

std::vector<std::string> rarVolumesOf(const std::string &sfv) {
    static const Pattern LINE("[ \\t]*([^; \\t].*?)[ \\t]+[0-9A-Fa-f]{8}[ \\t]*");
    std::vector<std::string> archives; // in the order of the .sfv
    std::map<std::string, std::map<long, std::vector<std::string>>> volumes;
    const std::string text = isValidUtf8(sfv) ? sfv : fromLatin1(sfv);
    for (size_t start = 0; start < text.size();) {
        size_t end = std::min(text.find_first_of("\r\n", start), text.size());
        auto line = LINE.groups(std::string_view(text).substr(start, end - start));
        start = end + 1;
        auto place = line ? placeOf((*line)[1]) : std::nullopt;
        if (!place) {
            continue;
        }
        auto &[archive, number] = *place;
        if (!volumes.count(archive)) {
            archives.push_back(archive);
        }
        std::vector<std::string> &names = volumes[archive][number];
        if (std::find(names.begin(), names.end(), (*line)[1]) == names.end()) {
            names.push_back((*line)[1]);
        }
    }
    std::vector<std::string> all;
    for (const std::string &archive : archives) {
        for (const auto &[number, names] : volumes[archive]) {
            all.insert(all.end(), names.begin(), names.end());
        }
    }
    return all;
}

std::string srrPath(const std::string &directory, const std::string &section, const std::string &release) {
    std::string path = directory + "/" + encoded(section.empty() ? "default" : section);
    size_t start = release.starts_with("/") ? 1 : 0;
    if (start == release.size()) {
        throw std::runtime_error("not a release directory: the section base directory itself");
    }
    while (start <= release.size()) {
        size_t end = std::min(release.find('/', start), release.size());
        path += "/" + encoded(release.substr(start, end - start));
        start = end + 1;
    }
    return path + ".srr";
}

} // namespace drftpd
