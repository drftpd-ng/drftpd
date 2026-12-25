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

#include "messages.h"

#include <string>
#include <string_view>

namespace drftpd {

/** Reads an SFV: one "name crc" entry per line; comments and lines that are not an entry are skipped. */
SfvInfo parseSfv(std::string_view text);
/** The strict check of sfv.strict: the first problem, or an empty string. */
std::string findSfvProblem(std::string_view text);

/** Reads every file in a zip and compares its CRC. Throws std::runtime_error with the first problem. */
void checkZip(const std::string &file);
/** The number of disks that a file_id.diz in the zip announces. */
DizInfo readDiz(const std::string &file);
/** The Y of the first [X/Y] in a diz, 0 without one. */
int dizTotal(std::string_view diz);

std::string base64Mime(std::string_view data);

} // namespace drftpd
