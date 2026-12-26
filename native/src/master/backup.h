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

#include <string>

namespace drftpd {

/**
 * Copies the data of the site before this master changes it for the first time: to backup-before-6.0-<time> in the same
 * directory. Afterwards backup-6.0.txt is there, and later starts do nothing. Returns the directory with the copy, empty
 * when there was nothing to do. Throws std::runtime_error when it fails, and the data is as it was.
 */
std::string backupBeforeFirstStart(const std::string &userdata);

} // namespace drftpd
