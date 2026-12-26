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

#include "net.h"

#include <functional>
#include <string>
#include <thread>
#include <vector>

/** Accepts the connections of slaves and FTP clients. */
namespace drftpd {

class Listeners {
public:
    using Handler = std::function<void(Fd fd, const Address &from)>;

    Listeners() = default;
    Listeners(const Listeners &) = delete;
    ~Listeners() { stop(); }

    /** On each address, or on all interfaces. The handler must not block. Throws NetError. */
    void start(const BindAddresses &bind, int port, const std::string &what, const Handler &handler);
    void stop();

private:
    std::vector<Fd> _sockets;
    std::vector<std::thread> _threads;
    std::atomic<bool> _stopping{false};
};

/** The user name that the ident server of the other side gives for the connection; empty when there is none. */
std::string askIdent(int fd, int timeoutMillis);

} // namespace drftpd
