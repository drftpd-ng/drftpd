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

#include "javastream.h"
#include "net.h"

#include <atomic>
#include <mutex>

namespace drftpd {

/** The TLS connection between master and slave, with one Java object stream each way. One thread reads, any sends. */
class ObjectLink {
public:
    ObjectLink(const java::Peer &peer, int64_t timeoutMillis);
    ObjectLink(const ObjectLink &) = delete;
    ~ObjectLink();

    void readHeader() { _reader.header(); }
    java::ValuePtr read() { return _reader.message(); }
    void send(const std::string &message);
    /** Ends the calls of the other threads, which throw then. */
    void close() { _closed = true; shutdown(_fd.get(), SHUT_RDWR); }
    void setTimeout(int64_t millis) { _timeout = millis; }
    /** Runs whenever nothing was received for a second. */
    void whenIdle(std::function<void()> f) { _idle = std::move(f); }

protected:
    void handshake(const std::string &with, int timeoutMillis);

    std::shared_ptr<TlsContext> _tls;
    Fd _fd;
    SSL *_ssl = nullptr;

private:
    void readFully(char *data, size_t size);

    const java::Peer &_peer;
    std::atomic<int64_t> _timeout;
    std::atomic<bool> _closed{false};
    std::function<void()> _idle;
    std::mutex _sslMutex;  // OpenSSL: one call at a time for a connection
    std::mutex _sendMutex; // one message at a time
    char _buffer[16384];
    size_t _position = 0, _length = 0;
    java::Reader _reader;
};

} // namespace drftpd
