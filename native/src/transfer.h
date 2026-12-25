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
#include "net.h"

#include <atomic>
#include <memory>
#include <mutex>
#include <optional>
#include <string>

namespace drftpd {

class Slave;

/** One data connection of a client (or another site), and the file that goes through it. */
class Transfer {
public:
    struct Connection {
        bool encrypted = false;
        bool tlsClient = false; // SSCN ON / CPSV: this side starts the TLS handshake
        Fd listener;            // passive
        std::optional<Address> address; // active
        uint16_t port = 0;      // of the listener, or to connect to
    };

    Transfer(Slave &slave, Connection connection);

    int32_t index() const { return _index; }
    uint16_t port() const { return _connection.port; }
    TransferStatus status() const;
    bool isFinished() const { return _finished; }
    bool isUploadOf(const std::string &path) const;

    /** Stores a file. Returns the final status; throws SlaveError. */
    TransferStatus receive(const std::string &path, const std::string &peerMask, int64_t minSpeed, int64_t maxSpeed);
    TransferStatus send(const std::string &path, int64_t offset, const std::string &peerMask, int64_t minSpeed,
                        int64_t maxSpeed);
    void abort(const std::string &reason);
    /** Aborts a passive transfer that no STOR or RETR has used in time. */
    void expireIfUnused(Clock::duration timeout);

private:
    void begin(const std::string &uploadPath);
    void connect(const std::string &peerMask);
    void pump(int file, bool upload, const std::shared_ptr<Transfer> &source, int64_t minSpeed, int64_t maxSpeed,
              bool checksum);
    void end();
    std::string abortReason() const;

    Slave &_slave;
    const int32_t _index;
    const Clock::time_point _created = Clock::now();
    Connection _connection;
    std::unique_ptr<DataStream> _stream;

    mutable std::mutex _mutex; // _begun, _reason, _uploadPath and the listener before the transfer begins
    bool _begun = false;
    std::string _reason;
    std::string _uploadPath;

    std::atomic<bool> _aborted{false};
    std::atomic<bool> _finished{false};
    std::atomic<int64_t> _startedAt{0}; // milliseconds of the steady clock, 0 before
    std::atomic<int64_t> _finishedAt{0};
    std::atomic<int64_t> _transferred{0};
    std::atomic<uint32_t> _checksum{0};
};

} // namespace drftpd
