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
#include "link.h"

#include <algorithm>
#include <cerrno>
#include <cstring>
#include <openssl/err.h>
#include <openssl/ssl.h>
#include <poll.h>

namespace drftpd {

ObjectLink::ObjectLink(const java::Peer &peer, int64_t timeoutMillis)
    : _peer(peer), _timeout(timeoutMillis),
      _reader(peer, [this](char *data, size_t size) { readFully(data, size); }) {
}

void ObjectLink::handshake(const std::string &with, int timeoutMillis) {
    auto end = Clock::now() + std::chrono::milliseconds(timeoutMillis);
    for (;;) {
        ERR_clear_error();
        int rc = SSL_do_handshake(_ssl);
        if (rc == 1) {
            return;
        }
        int error = SSL_get_error(_ssl, rc);
        if (error != SSL_ERROR_WANT_READ && error != SSL_ERROR_WANT_WRITE) {
            throw NetError("The TLS handshake failed with " + with + " (" + opensslError() + ")");
        }
        if (Clock::now() >= end) {
            throw NetError("The TLS handshake timed out with " + with);
        }
        waitFor(_fd.get(), error == SSL_ERROR_WANT_READ ? POLLIN : POLLOUT, 1000);
    }
}

ObjectLink::~ObjectLink() {
    SSL_free(_ssl);
}

void ObjectLink::readFully(char *data, size_t size) {
    auto last = Clock::now();
    while (size > 0) {
        if (_position == _length) {
            int rc, error;
            size_t n = 0;
            {
                std::lock_guard lock(_sslMutex);
                ERR_clear_error();
                errno = 0;
                rc = SSL_read_ex(_ssl, _buffer, sizeof _buffer, &n);
                error = rc == 1 ? 0 : SSL_get_error(_ssl, rc);
                if (error == SSL_ERROR_ZERO_RETURN || error == SSL_ERROR_SYSCALL || error == SSL_ERROR_SSL) {
                    throw NetError(std::string("Lost connection to ") + _peer.name);
                }
            }
            if (rc != 1) {
                if (Clock::now() - last > std::chrono::milliseconds(_timeout)) {
                    throw NetError(std::string("Received nothing from ") + _peer.name + " in "
                            + std::to_string(_timeout) + " milliseconds");
                }
                if (_closed) {
                    throw NetError(std::string("The connection to ") + _peer.name + " was closed");
                }
                if (!waitFor(_fd.get(), error == SSL_ERROR_WANT_WRITE ? POLLOUT : POLLIN, 1000) && _idle) {
                    _idle();
                }
                continue;
            }
            _position = 0;
            _length = n;
            last = Clock::now();
        }
        size_t n = std::min(size, _length - _position);
        memcpy(data, _buffer + _position, n);
        _position += n;
        data += n;
        size -= n;
    }
}

void ObjectLink::send(const std::string &message) {
    std::lock_guard sending(_sendMutex);
    auto last = Clock::now();
    for (size_t done = 0; done < message.size();) {
        int rc, error;
        size_t n = 0;
        {
            std::lock_guard lock(_sslMutex);
            ERR_clear_error();
            rc = SSL_write_ex(_ssl, message.data() + done, message.size() - done, &n);
            error = rc == 1 ? 0 : SSL_get_error(_ssl, rc);
        }
        if (rc == 1) {
            done += n;
            last = Clock::now();
            continue;
        }
        if (error != SSL_ERROR_WANT_READ && error != SSL_ERROR_WANT_WRITE) {
            throw NetError(std::string("Lost connection to ") + _peer.name);
        }
        if (_closed || Clock::now() - last > std::chrono::milliseconds(_timeout)) {
            throw NetError(std::string(_peer.name) + " does not read what is sent to it");
        }
        waitFor(_fd.get(), error == SSL_ERROR_WANT_READ ? POLLIN : POLLOUT, 1000);
    }
}

} // namespace drftpd
