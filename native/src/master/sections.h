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

#include <memory>
#include <mutex>
#include <optional>
#include <set>
#include <string>
#include <vector>

/** The sections of the site: its top directories, or those of config/sections.conf. */
namespace drftpd {

class Vfs;

/** The date patterns of 5.0, such as MMdd or yyyy-MM-dd. */
class DatePattern {
public:
    /** Throws std::runtime_error when it has a letter that is not known, or none at all. */
    DatePattern(const std::string &pattern, bool weekStartsOnMonday);
    std::string format(const tm &time) const;

private:
    struct Part {
        char letter; // 0 for plain text
        size_t length = 0;
        std::string text = {};
    };
    std::vector<Part> _parts;
    bool _weekStartsOnMonday;
};

struct Section {
    std::string name, path, color = "15";
    std::string current; // the directory of today when it is dated, else the path
    bool isDated = false;
};

class Sections {
public:
    /** Throws std::runtime_error when sections.conf is wrong. */
    static std::shared_ptr<const Sections> load(const Properties &masterConfig);

    std::vector<Section> all(Vfs &vfs) const; // sorted by name
    std::optional<Section> named(const std::string &name, Vfs &vfs) const;
    /** The section that a directory belongs to. */
    std::optional<Section> of(const std::string &directory) const;

    /** The directories that a dated section has had or will have from 1990 to next year, relative to its path. */
    std::set<std::string> dates(const Section &section) const;

    /** Makes the directories and links of dated sections for today, and at first all directories if configured. */
    void makeDirectories(Vfs &vfs) const;

private:
    struct Configured {
        Section section;
        std::optional<DatePattern> date;
        std::string linkSuffix;
        std::string made = {}; // the last directory that was made
    };
    static Section today(const Configured &section);

    bool _isConfigured = false, _makesAll = false;
    mutable std::mutex _mutex; // for made
    mutable std::vector<Configured> _sections;
};

} // namespace drftpd
