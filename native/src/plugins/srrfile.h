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

#include <cstdint>
#include <string>
#include <vector>

/** SRR files, from which the RAR volumes of a release can be made again out of its unpacked files. */
namespace drftpd {

class SrrWriter {
public:
    /** The functions throw std::runtime_error for a name or a file that is too long. */
    explicit SrrWriter(const std::string &appName);
    void addFile(const std::string &name, const std::string &data);
    /** The blocks as the slave sends them. */
    void addVolume(const std::string &name, const std::string &blocks, bool recoveryRemoved);
    const std::string &content() const { return _out; }

private:
    void add(uint8_t type, uint16_t flags, const std::string &name, const std::string *size, const std::string &data);
    std::string _out;
};

/** The RAR volumes in the text of an .sfv: archive after archive, each from its first volume to its last. */
std::vector<std::string> rarVolumesOf(const std::string &sfv);

/** The file for a release: its path in the section below the directory, with names that any file system takes. */
std::string srrPath(const std::string &directory, const std::string &section, const std::string &release);

} // namespace drftpd
