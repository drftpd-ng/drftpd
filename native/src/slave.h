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
#include "storage.h"
#include "transfer.h"

#include <atomic>
#include <condition_variable>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <string>

namespace drftpd {

/** The TLS connection to the master. One thread reads, any thread sends. */
class MasterLink {
public:
    MasterLink(const Properties &p, const BindAddresses &bind);
    ~MasterLink();

    java::ValuePtr read() { return _reader.message(); }
    void send(const std::string &message);
    void readHeader() { _reader.header(); }

private:
    void readFully(char *data, size_t size);

    std::shared_ptr<TlsContext> _tls;
    Fd _fd;
    SSL *_ssl = nullptr;
    int64_t _timeout;
    std::mutex _sslMutex;  // OpenSSL: one call at a time for a connection
    std::mutex _sendMutex; // one message at a time
    char _buffer[16384];
    size_t _position = 0, _length = 0;
    java::Reader _reader;
};

class Slave {
public:
    explicit Slave(const Properties &p);

    void run(); // until the connection to the master ends; throws then

    Storage &storage() { return _storage; }
    std::shared_ptr<TlsContext> dataTls() const { return _dataTls; }
    const BindAddresses &dataBind() const { return _dataBind; }
    int bufferSize() const { return _bufferSize; }
    bool uploadChecksums() const { return _uploadChecksums; }
    bool downloadChecksums() const { return _downloadChecksums; }

    void send(const std::string &message);
    void removeTransfer(int32_t index);
    std::shared_ptr<Transfer> uploadOf(const std::string &path) const; // null when nobody uploads it

private:
    using Handler = std::function<void(const Command &)>;

    void handshake();
    void handle(const Command &c);
    void registerBasic();
    void registerZipscript();
    void registerMedia();
    void registerSrr();
    void registerSpeedTest();
    void add(const std::string &command, Handler handler) { _handlers[command] = std::move(handler); }
    std::optional<std::string> announcedAddresses() const;

    void connectCommand(const Command &c);
    void listenCommand(const Command &c);
    void transferCommand(const Command &c, bool upload);
    void abortCommand(const Command &c);
    void remergeCommand(const Command &c);
    void remerge(const Command &c);
    void addTransfer(const std::string &commandIndex, Transfer::Connection connection);
    std::shared_ptr<Transfer> transfer(int32_t index) const;
    void expireListeners();

    const Properties _config;
    const BindAddresses _bind, _masterBind, _dataBind;
    Storage _storage;
    std::shared_ptr<TlsContext> _dataTls;
    int _bufferSize, _maxPath, _minPort = 0, _maxPort = 0, _listenerTimeout = 0;
    bool _uploadChecksums, _downloadChecksums, _allowMissingProtocols;

    std::map<std::string, Handler> _handlers;
    std::vector<std::string> _protocols;
    std::unique_ptr<MasterLink> _link;

    mutable std::mutex _transfersMutex;
    std::map<int32_t, std::shared_ptr<Transfer>> _transfers;

    std::atomic<bool> _remerging{false};
    std::mutex _pauseMutex;
    std::condition_variable _pauseChanged;
    bool _paused = false;
};

/** The state of this machine and process for SITE SLAVES and the like. */
SystemInfo collectSystemInfo(const std::vector<RootPtr> &roots);
void primeSystemInfo(); // the CPU load is measured since the previous call

std::string displayVersion();

} // namespace drftpd
