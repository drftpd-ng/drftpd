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

#include "commands.h"
#include "net.h"

namespace drftpd {

/** SITE DOCTOR: what is wrong with the configuration or the slaves, before somebody notices. */
struct Finding {
    enum Level { Ok, Warn, Fail };
    Level level;
    std::string check, message;

    std::string line() const; // "WARN tls: ..."
};

/** What to say about a certificate: whether it is valid now, and for more than 30 days. */
Finding checkValidity(const std::string &what, const CertificateValidity &validity, int64_t now);

void addDoctorCommands(Commands &commands);

} // namespace drftpd
