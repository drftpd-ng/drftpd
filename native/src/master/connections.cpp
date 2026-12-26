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
#include "connections.h"

#include <cerrno>
#include <fcntl.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <unistd.h>

namespace drftpd {

void Listeners::start(const BindAddresses &bind, int port, const std::string &what, const Handler &handler) {
    std::vector<std::optional<Address>> addresses(bind.addresses().begin(), bind.addresses().end());
    if (addresses.empty()) {
        addresses.push_back(std::nullopt);
    }
    std::vector<Fd> sockets;
    for (const auto &address : addresses) {
        std::string where = (address ? address->text() : "all interfaces") + " port " + std::to_string(port);
        uint16_t bound = 0;
        try {
            sockets.push_back(listenInRange(port, port, 0, address, bound));
        } catch (const NetError &e) {
            throw NetError("Cannot listen for " + what + " on " + where + " (" + bind.key() + " in master.conf): "
                    + e.what());
        }
        ::listen(sockets.back().get(), 128); // listenInRange() is for one connection
        logInfo("Listening for " + what + " on " + where);
    }
    _stopping = false;
    for (Fd &socket : sockets) {
        int fd = socket.get();
        _sockets.push_back(std::move(socket));
        _threads.emplace_back([this, fd, what, handler] {
            while (!_stopping) {
                if (!waitFor(fd, POLLIN, 500)) {
                    continue;
                }
                sockaddr_storage sa{};
                socklen_t length = sizeof sa;
                Fd client(accept(fd, reinterpret_cast<sockaddr *>(&sa), &length));
                if (!client) {
                    if (errno != EAGAIN && errno != EWOULDBLOCK && errno != ECONNABORTED && errno != EINTR) {
                        logError("Could not accept a connection for " + what + ": " + errnoText(errno));
                        std::this_thread::sleep_for(std::chrono::milliseconds(200)); // no descriptors left, mostly
                    }
                    continue;
                }
                fcntl(client.get(), F_SETFD, FD_CLOEXEC);
                fcntl(client.get(), F_SETFL, fcntl(client.get(), F_GETFL) | O_NONBLOCK);
                int on = 1;
                setsockopt(client.get(), IPPROTO_TCP, TCP_NODELAY, &on, sizeof on);
                setsockopt(client.get(), SOL_SOCKET, SO_KEEPALIVE, &on, sizeof on);
                Address from = Address::of(sa);
                try {
                    handler(std::move(client), from);
                } catch (const std::exception &e) {
                    logError("Could not handle the connection from " + from.text() + ": " + e.what());
                }
            }
        });
    }
}

void Listeners::stop() {
    _stopping = true;
    for (std::thread &thread : _threads) {
        thread.join();
    }
    _threads.clear();
    _sockets.clear();
}

std::string askIdent(int fd, int timeoutMillis) {
    try {
        sockaddr_storage local{}, remote{};
        socklen_t length = sizeof local, remoteLength = sizeof remote;
        if (getsockname(fd, reinterpret_cast<sockaddr *>(&local), &length) != 0
                || getpeername(fd, reinterpret_cast<sockaddr *>(&remote), &remoteLength) != 0) {
            return "";
        }
        auto portOf = [](const sockaddr_storage &sa) {
            return std::to_string(ntohs(sa.ss_family == AF_INET6 ? reinterpret_cast<const sockaddr_in6 &>(sa).sin6_port
                                                                : reinterpret_cast<const sockaddr_in &>(sa).sin_port));
        };
        static const std::atomic<bool> never{false};
        Fd ident = connectTo(Address::of(remote), 113, Address::of(local), 0, timeoutMillis, never);
        std::string request = portOf(remote) + " , " + portOf(local) + "\r\n", reply;
        if (::send(ident.get(), request.data(), request.size(), MSG_NOSIGNAL) != ssize_t(request.size())) {
            return "";
        }
        auto end = Clock::now() + std::chrono::milliseconds(timeoutMillis);
        while (reply.find('\n') == std::string::npos && reply.size() < 1024) {
            auto left = std::chrono::duration_cast<std::chrono::milliseconds>(end - Clock::now()).count();
            if (left <= 0 || !waitFor(ident.get(), POLLIN, int(left))) {
                return "";
            }
            char buffer[256];
            ssize_t n = recv(ident.get(), buffer, sizeof buffer, 0);
            if (n <= 0) {
                break;
            }
            reply.append(buffer, size_t(n));
        }
        // 6193, 23 : USERID : UNIX : name
        std::vector<std::string> parts = split(reply.substr(0, reply.find('\n')), ':');
        if (parts.size() < 4 || !equalsIgnoreCase(trim(parts[1]), "USERID")) {
            return "";
        }
        std::string name = trim(parts[3]);
        return name.find('@') == std::string::npos ? name : "";
    } catch (const NetError &e) {
        logDebug(std::string("No ident reply: ") + e.what());
        return "";
    }
}

} // namespace drftpd
