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
#include "transfer.h"

#include "crc32.h"
#include "slave.h"

#include <cerrno>
#include <fcntl.h>
#include <thread>
#include <unistd.h>

namespace drftpd {

static constexpr int CONNECT_TIMEOUT = 10000;
static constexpr int STEP = 100; // how long one wait may take: aborts, reports and speed checks happen in between
static constexpr size_t MIN_BUFFER = 256 * 1024;

static int32_t nextIndex() {
    static std::atomic<int32_t> next{0};
    return next++;
}

static int64_t steadyMillis() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now().time_since_epoch()).count();
}

Transfer::Transfer(Slave &slave, Connection connection)
    : _slave(slave), _index(nextIndex()), _connection(std::move(connection)) {}

TransferStatus Transfer::status() const {
    TransferStatus s;
    s.index = _index;
    s.checksum = _checksum;
    s.transferred = _transferred;
    s.finished = _finished || _aborted;
    if (_startedAt) {
        s.elapsed = (_finishedAt ? _finishedAt.load() : steadyMillis()) - _startedAt;
    }
    return s;
}

bool Transfer::isUploadOf(const std::string &path) const {
    std::lock_guard lock(_mutex);
    return _begun && !_uploadPath.empty() && compareIgnoreCase(_uploadPath, path) == 0;
}

std::string Transfer::abortReason() const {
    std::lock_guard lock(_mutex);
    return _reason;
}

void Transfer::abort(const std::string &reason) {
    bool unused;
    {
        std::lock_guard lock(_mutex);
        if (_aborted) {
            return;
        }
        logWarn("Aborting transfer " + std::to_string(_index) + ": " + reason);
        _reason = reason;
        _aborted = true; // the thread of the transfer sees it at its next step
        unused = !_begun;
        if (unused) {
            _connection.listener.reset(); // nobody else will: give the port back
        }
    }
    if (unused) {
        _slave.removeTransfer(_index);
    }
}

void Transfer::expireIfUnused(Clock::duration timeout) {
    {
        std::lock_guard lock(_mutex);
        if (_begun || Clock::now() - _created < timeout) {
            return;
        }
    }
    abort("Unused passive listener expired before STOR/RETR");
}

void Transfer::begin(const std::string &uploadPath) {
    std::lock_guard lock(_mutex);
    if (_aborted) {
        throw SlaveError(ErrorKind::IO, "Transfer was aborted before starting: " + _reason);
    }
    if (_begun) {
        throw SlaveError(ErrorKind::IO, "Transfer " + std::to_string(_index) + " is already in use");
    }
    _begun = true;
    _uploadPath = uploadPath;
}

/** Whatever happened: the connection is closed and the slave forgets the transfer. */
void Transfer::end() {
    if (!_finished) {
        _finishedAt = steadyMillis();
        _finished = true;
    }
    _connection.listener.reset();
    _stream.reset();
    _slave.removeTransfer(_index);
}

void Transfer::connect(const std::string &peerMask) {
    try {
        std::shared_ptr<TlsContext> tls;
        if (_connection.encrypted) {
            tls = _slave.dataTls();
            if (!tls) {
                throw NetError("TLS data transfers are disabled on this slave, see its log");
            }
        }
        Fd fd;
        if (_connection.address) {
            std::optional<Address> bind = _slave.dataBind().forFamily(_connection.address->family());
            fd = connectTo(*_connection.address, _connection.port, bind, _slave.bufferSize(), CONNECT_TIMEOUT,
                    _aborted);
        } else {
            fd = acceptOne(_connection.listener.get(), CONNECT_TIMEOUT, _aborted);
            _connection.listener.reset();
        }
        if (!hostMaskMatches(peerMask, Address::peerOf(fd.get()))) {
            throw SlaveError(ErrorKind::TransferDenied,
                    "The IP that connected to the Socket was not the one that was expected.");
        }
        _stream = std::make_unique<DataStream>(std::move(fd), tls, _connection.tlsClient, _aborted);
        _stream->handshake(CONNECT_TIMEOUT);
    } catch (const NetError &e) {
        std::string reason = abortReason();
        throw SlaveError(ErrorKind::IO, _aborted ? "Transfer was aborted - " + reason : e.what());
    }
}

TransferStatus Transfer::receive(const std::string &path, const std::string &peerMask, int64_t minSpeed,
                                 int64_t maxSpeed) {
    begin(path);
    try {
        std::string physicalPath;
        Fd file(_slave.storage().create(path, physicalPath));
        connect(peerMask);
        logInfo("UL: " + path + _stream->tlsText());
        pump(file.get(), true, nullptr, minSpeed, maxSpeed, _slave.uploadChecksums());
        if (close(file.release()) != 0) { // a full or broken network disk can report it only here
            throw SlaveError(ErrorKind::TransferFailed, "Unable to write " + path + ": " + errnoText(errno));
        }
        _stream->finish();
    } catch (...) {
        end();
        throw;
    }
    end();
    _slave.send(message::diskStatus(_slave.storage().diskStatus()));
    return status();
}

TransferStatus Transfer::send(const std::string &path, int64_t offset, const std::string &peerMask, int64_t minSpeed,
                              int64_t maxSpeed) {
    begin("");
    try {
        Fd file(open(_slave.storage().find(path).c_str(), O_RDONLY | O_CLOEXEC));
        if (!file || (offset > 0 && lseek(file.get(), offset, SEEK_SET) < 0)) {
            throw SlaveError(errno == ENOENT ? ErrorKind::FileNotFound : ErrorKind::IO,
                    "Unable to open " + path + ": " + errnoText(errno));
        }
#ifdef POSIX_FADV_SEQUENTIAL
        posix_fadvise(file.get(), 0, 0, POSIX_FADV_SEQUENTIAL);
#endif
        connect(peerMask);
        logInfo("DL: " + path + _stream->tlsText());
        // a file that is still being uploaded is sent as it comes in
        pump(file.get(), false, _slave.uploadOf(path), minSpeed, maxSpeed, _slave.downloadChecksums());
        _stream->finish();
    } catch (...) {
        end();
        throw;
    }
    end();
    return status();
}

static void writeAll(int file, const char *data, size_t size) {
    while (size > 0) {
        ssize_t n = write(file, data, size);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            throw NetError("Unable to write the file: " + errnoText(errno));
        }
        data += n;
        size -= size_t(n);
    }
}

void Transfer::pump(int file, bool upload, const std::shared_ptr<Transfer> &source, int64_t minSpeed,
                    int64_t maxSpeed, bool checksum) {
    std::unique_ptr<char[]> buffer(new char[std::max(MIN_BUFFER, size_t(_slave.bufferSize()))]);
    const size_t capacity = std::max(MIN_BUFFER, size_t(_slave.bufferSize()));
    size_t position = 0, length = 0; // download: the part of the buffer that is still to be sent
    bool sourceFinished = !source;
    _startedAt = steadyMillis();
    int64_t lastReport = _startedAt, nextSpeedCheck = _startedAt + 500; // later the first time: TCP starts slowly
    try {
        for (;;) {
            if (_aborted) {
                throw SlaveError(ErrorKind::TransferFailed, "Transfer was aborted - " + abortReason());
            }
            int64_t now = steadyMillis(), elapsed = now - _startedAt;
            if (now - lastReport >= 1000) {
                _slave.send(message::transferStatus(status()));
                lastReport = now;
            }
            if (minSpeed > 0 && now >= nextSpeedCheck) {
                int64_t speed = elapsed > 0 ? _transferred * 1000 / elapsed : 0;
                if (speed < minSpeed) {
                    throw SlaveError(ErrorKind::TransferSlow, "Transfer was aborted - '" + std::to_string(speed)
                            + "' is < '" + std::to_string(minSpeed) + "'");
                }
                nextSpeedCheck = now + 200;
            }
            size_t chunk = capacity;
            if (maxSpeed > 0) {
                // the average since the start stays at the limit
                int64_t early = int64_t(double(_transferred) * 1000 / double(maxSpeed)) - elapsed;
                if (early > 0) {
                    std::this_thread::sleep_for(std::chrono::milliseconds(std::min<int64_t>(early, STEP)));
                    continue;
                }
                chunk = std::min<size_t>(capacity, size_t(std::max<int64_t>(maxSpeed / 20, 1)));
            }

            if (upload) {
                long n = _stream->read(buffer.get(), chunk, STEP);
                if (n == 0) {
                    break;
                }
                if (n > 0) {
                    if (checksum) {
                        _checksum = crc32(_checksum, buffer.get(), size_t(n));
                    }
                    writeAll(file, buffer.get(), size_t(n));
                    _transferred += n;
                }
                continue;
            }

            if (position == length) {
                bool wasFinished = sourceFinished || source->isFinished(); // before the read: nothing can follow it
                ssize_t n = read(file, buffer.get(), capacity);
                if (n < 0 && errno != EINTR) {
                    throw NetError("Unable to read the file: " + errnoText(errno));
                }
                if (n == 0) {
                    if (wasFinished) {
                        break;
                    }
                    std::this_thread::sleep_for(std::chrono::milliseconds(20)); // the upload has to catch up
                }
                if (n <= 0) {
                    continue;
                }
                if (checksum) {
                    _checksum = crc32(_checksum, buffer.get(), size_t(n));
                }
                position = 0;
                length = size_t(n);
            }
            size_t n = _stream->write(buffer.get() + position, std::min(chunk, length - position), STEP);
            position += n;
            _transferred += int64_t(n);
        }
    } catch (const NetError &e) {
        logWarn("Transfer " + std::to_string(_index) + " failed: " + e.what());
        throw SlaveError(ErrorKind::TransferFailed, _aborted ? "Transfer was aborted - " + abortReason() : e.what());
    }
    _finishedAt = steadyMillis();
}

} // namespace drftpd
