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

/** The password formats of the user files (_encryption). */
namespace drftpd {

enum class PasswordFormat { Plain, Md2, Md5, Sha1, Sha256, Sha384, Sha512, Bcrypt, Glftpd, Argon2 };

/** passcrypt of encryptedbeanuser.conf; bcrypt for an unknown name. */
PasswordFormat passwordFormat(const std::string &name);
bool checkPassword(PasswordFormat format, const std::string &stored, const std::string &password);
/** With a new salt. Throws std::invalid_argument when this format can not hold the password. */
std::string encodePassword(PasswordFormat format, const std::string &password);

std::string toLatin1(const std::string &utf8); // '?' for what Latin-1 does not have
std::string fromLatin1(const std::string &latin1);

} // namespace drftpd
