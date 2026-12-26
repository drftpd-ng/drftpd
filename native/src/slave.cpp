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
#include "slave.h"

#include "crc32.h"
#include "version.h"
#include "zipscript.h"

#include <algorithm>
#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <openssl/err.h>
#include <openssl/ssl.h>
#include <poll.h>
#include <sys/resource.h>
#include <thread>
#include <unistd.h>
#ifdef __linux__
#include <sys/syscall.h>
#endif

namespace drftpd {

std::string displayVersion() {
    return std::string("DrFTPD ") + DRFTPD_VERSION + (*DRFTPD_COMMIT ? " (" DRFTPD_COMMIT ")" : "");
}

/** Shown by the master where a Java slave has its Java version. */
static const char *RUNTIME = "none (C++ slave)";

static int parseInt(const Properties &p, const std::string &key, const std::string &fallback) {
    int64_t value;
    try {
        value = parseLong(trim(p.get(key, fallback)));
    } catch (const std::invalid_argument &e) {
        throw std::runtime_error(key + " in slave.conf: " + e.what());
    }
    if (value < 0 || value > INT32_MAX) {
        throw std::runtime_error(key + " in slave.conf is out of range");
    }
    return int(value);
}

static int64_t parseArgument(const Command &c, size_t i) {
    try {
        return parseLong(c.arg(i));
    } catch (const std::invalid_argument &e) {
        throw SlaveError(ErrorKind::IO, "Invalid argument of the command " + c.name + ": " + e.what());
    }
}

// ---- MasterLink ----

MasterLink::MasterLink(const Properties &p, const BindAddresses &bind)
    : _timeout(parseInt(p, "slave.timeout", "60000")),
      _reader([this](char *data, size_t size) { readFully(data, size); }) {
    std::string host = trim(p.require("master.host"));
    int port = parseInt(p, "master.bindport", "");
    _tls = TlsContext::forMasterLink(p, host);
    Address address = Address::resolve(host);
    static const std::atomic<bool> never{false};
    _fd = connectTo(address, uint16_t(port), bind.forFamily(address.family()), 0, 10000, never);
    _ssl = _tls->open(_fd.get(), true);
    auto end = Clock::now() + std::chrono::seconds(10);
    for (;;) {
        ERR_clear_error();
        int rc = SSL_do_handshake(_ssl);
        if (rc == 1) {
            break;
        }
        int error = SSL_get_error(_ssl, rc);
        if (error != SSL_ERROR_WANT_READ && error != SSL_ERROR_WANT_WRITE) {
            throw NetError("Handshake failure, maybe the master isn't SSL ready or SSL is disabled (" + opensslError()
                    + ")");
        }
        if (Clock::now() >= end) {
            throw NetError("The TLS handshake with the master timed out");
        }
        waitFor(_fd.get(), error == SSL_ERROR_WANT_READ ? POLLIN : POLLOUT, 1000);
    }
    _tls->checkPeer(_ssl, "the master");
    if (_tls->sharesKeyWithPeer(_ssl)) {
        logWarn("This slave uses the same TLS key as the master (a copy of the master's keystore): anyone with this "
                "slave's files can pose as the master. Run genkey on the slave to give it its own key. See "
                "UPGRADING.txt");
    }
}

MasterLink::~MasterLink() {
    SSL_free(_ssl);
}

void MasterLink::readFully(char *data, size_t size) {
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
                    throw NetError("Lost connection to the master, may have been kicked offline");
                }
            }
            if (rc != 1) {
                if (Clock::now() - last > std::chrono::milliseconds(_timeout)) {
                    throw NetError("Slave is going offline as it hasn't received any communication from the master in "
                            + std::to_string(_timeout) + " milliseconds");
                }
                waitFor(_fd.get(), error == SSL_ERROR_WANT_WRITE ? POLLOUT : POLLIN, 1000);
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

void MasterLink::send(const std::string &message) {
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
            throw NetError("Lost connection to the master");
        }
        if (Clock::now() - last > std::chrono::milliseconds(_timeout)) {
            throw NetError("The master does not read what the slave sends");
        }
        waitFor(_fd.get(), error == SSL_ERROR_WANT_READ ? POLLIN : POLLOUT, 1000);
    }
}

// ---- Slave ----

static BindAddresses roleBind(const Properties &p, const std::string &key, const BindAddresses &fallback,
                              const std::string &role) {
    BindAddresses bind = BindAddresses::resolveRole(p, key, fallback);
    if (bind.key() == key || bind.isList()) {
        bind.checkBindable();
    }
    logInfo(role + " use " + bind.text() + " (" + bind.key() + ")");
    return bind;
}

Slave::Slave(const Properties &p)
    : _config(p), _bind(BindAddresses::resolve(p, "bind.ip")),
      _masterBind(roleBind(p, "bind.master.ip", _bind, "The link to the master")),
      _dataBind(roleBind(p, "bind.data.ip", _bind, "The data connections")), _storage(p),
      _bufferSize(parseInt(p, "bufferSize", "0")), _maxPath(parseInt(p, "maxPathLength", "4096")),
      _uploadChecksums(p.isTrue("enableuploadchecksums", true)),
      _downloadChecksums(p.isTrue("enabledownloadchecksums", true)),
      _allowMissingProtocols(p.isTrue("slave.allow_missing_protocols", false)) {
    TlsContext::checkDataSettings(p);
    try {
        _dataTls = TlsContext::forData(p);
    } catch (const NetError &e) {
        logWarn(std::string("SSL/TLS data transfers disabled - ") + e.what());
    }
    if (p.find("slave.portfrom") && p.find("slave.portto")) {
        _minPort = parseInt(p, "slave.portfrom", "");
        _maxPort = parseInt(p, "slave.portto", "");
        if (_minPort < 1 || _minPort > _maxPort || _maxPort > 65535) {
            throw std::runtime_error("slave.portfrom and slave.portto in slave.conf: 0 < portfrom <= portto <= 65535");
        }
    } else {
        logWarn("No port range in slave.conf, passive transfers use any free port");
    }
    _listenerTimeout = parseInt(p, "passive.listener.timeout.seconds", "0");
    if (_listenerTimeout != 0 && (_listenerTimeout < 30 || _listenerTimeout > 3600)) {
        logWarn("Invalid passive.listener.timeout.seconds (0 or 30..3600), passive listener expiry disabled");
        _listenerTimeout = 0;
    }
    registerBasic();
    registerZipscript();
    registerMedia();
    registerSrr();
    registerSpeedTest();
}

void Slave::send(const std::string &message) {
    _link->send(message);
}

void Slave::run() {
    logInfo("Slave " + _config.require("slave.name") + " connecting to master at " + _config.require("master.host")
            + ":" + _config.require("master.bindport"));
    _link = std::make_unique<MasterLink>(_config, _masterBind);
    // The master reads nothing but the name until it knows this slave
    send(java::STREAM_HEADER + message::slaveName(trim(_config.require("slave.name"))));
    _link->readHeader();
    handshake();
    send(message::diskStatus(_storage.diskStatus()));
    logInfo("Connected to the master");
    if (_listenerTimeout > 0) {
        std::thread([this] { expireListeners(); }).detach();
    }
    for (;;) {
        std::optional<Command> command = asCommand(_link->read());
        if (command) {
            // some commands take as long as a transfer or a remerge: none may hold up the next one
            std::thread([this, c = std::move(*command)] { handle(c); }).detach();
        }
    }
}

std::optional<std::string> Slave::announcedAddresses() const {
    if (_dataBind.key() != "bind.data.ip" || _dataBind.isAllInterfaces() || _dataBind.first()->isWildcard()) {
        return std::nullopt;
    }
    std::string text;
    size_t count = 0;
    for (const Address &a : _dataBind.addresses()) {
        if (++count > 16) {
            logWarn("bind.data.ip has more than 16 addresses, only the first 16 are sent to the master");
            break;
        }
        text += (text.empty() ? "" : ",") + a.text();
    }
    return text;
}

void Slave::handshake() {
    java::ValuePtr first = _link->read();
    if (std::optional<Command> refusal = asCommand(first)) {
        throw std::runtime_error("Master refused the connection (" + (refusal->args.empty() ? "" : refusal->args[0])
                + "), check the master log for the reason");
    }
    std::string missing;
    for (const std::string &protocol : asStringList(first)) {
        if (std::find(_protocols.begin(), _protocols.end(), protocol) == _protocols.end()) {
            missing += (missing.empty() ? "" : ", ") + protocol;
        }
    }
    bool ok = missing.empty() || _allowMissingProtocols;
    std::string problem = "The C++ slave does not have " + missing + " yet, which plugins of the master need";
    if (!missing.empty()) {
        logWarn(problem);
    }
    send(message::handshake(ok, problem, DRFTPD_VERSION, DRFTPD_COMMIT, RUNTIME, announcedAddresses()));
    if (!ok) {
        throw std::runtime_error("Handshake with the master failed. Remove these plugins from the master, use the "
                "Java slave, or set slave.allow_missing_protocols=true in slave.conf to go online without them");
    }
}

void Slave::handle(const Command &c) {
    std::optional<SlaveError> error;
    try {
        auto handler = _handlers.find(c.name);
        if (handler == _handlers.end()) {
            // Master and slave do not fit together, unless slave.allow_missing_protocols says that this is expected
            throw SlaveError(_allowMissingProtocols ? ErrorKind::IO : ErrorKind::Other,
                    c.name + " - Operation Not Supported");
        }
        handler->second(c);
        return;
    } catch (const SlaveError &e) {
        error = e;
    } catch (const std::exception &e) {
        error = SlaveError(ErrorKind::IO, e.what());
    }
    logWarn("Command " + c.name + " failed: " + error->what());
    try {
        send(message::error(c.index, *error));
    } catch (const std::exception &e) {
        logDebug(std::string("The error could not be sent: ") + e.what());
    }
}

void Slave::registerBasic() {
    _protocols.push_back("BasicProtocol");
    auto done = [this](const Command &c) { send(message::done(c.index)); };
    add("ping", done);
    add("connect", [this](const Command &c) { connectCommand(c); });
    add("listen", [this](const Command &c) { listenCommand(c); });
    add("receive", [this](const Command &c) { transferCommand(c, true); });
    add("send", [this](const Command &c) { transferCommand(c, false); });
    add("abort", [this](const Command &c) { abortCommand(c); });
    add("remerge", [this](const Command &c) { remergeCommand(c); });
    add("remergePause", [this, done](const Command &c) {
        std::lock_guard lock(_pauseMutex);
        _paused = true;
        done(c);
    });
    add("remergeResume", [this, done](const Command &c) {
        {
            std::lock_guard lock(_pauseMutex);
            _paused = false;
        }
        _pauseChanged.notify_all();
        done(c);
    });
    add("delete", [this, done](const Command &c) {
        _storage.remove(c.arg(0));
        send(message::diskStatus(_storage.diskStatus()));
        done(c);
    });
    add("rename", [this, done](const Command &c) {
        _storage.rename(c.arg(0), c.arg(1), c.arg(2));
        done(c);
    });
    add("checksum", [this](const Command &c) {
        send(message::checksum(c.index, _storage.checksum(c.arg(0))));
    });
    add("maxpath", [this](const Command &c) { send(message::maxPath(c.index, _maxPath)); });
    add("checkSSL", [this](const Command &c) { send(message::sslCheck(c.index, _dataTls != nullptr)); });
    add("sysinfo", [this](const Command &c) {
        send(message::systemInfo(c.index, collectSystemInfo(_storage.roots())));
    });
    add("shutdown", [](const Command &) {
        logInfo("The master has requested that I shutdown");
        _exit(0);
    });
}

static std::string readWholeFile(const std::string &path, size_t limit) {
    Fd in(open(path.c_str(), O_RDONLY | O_CLOEXEC));
    std::string text;
    char buffer[65536];
    ssize_t n = in ? 1 : -1;
    while (n > 0 && (n = read(in.get(), buffer, sizeof buffer)) > 0) {
        text.append(buffer, size_t(n));
        if (text.size() > limit) {
            throw SlaveError(ErrorKind::IO, "File is too large: " + path);
        }
    }
    if (n < 0) {
        throw SlaveError(ErrorKind::IO, "Unable to read " + path + ": " + errnoText(errno));
    }
    return text;
}

static std::string nameOf(const std::string &path) {
    return path.substr(path.rfind('/') + 1);
}

void Slave::registerZipscript() {
    _protocols.push_back("ZipscriptProtocol");
    add("sfvFile", [this](const Command &c) {
        std::string text = readWholeFile(_storage.find(c.arg(0)), 32 << 20);
        if (c.args.size() > 1 && c.args[1] == "strict") {
            std::string problem = findSfvProblem(text);
            if (!problem.empty()) {
                throw SlaveError(ErrorKind::IO, "Invalid SFV: " + problem);
            }
        }
        SfvInfo info = parseSfv(text);
        info.fileName = nameOf(c.arg(0));
        send(message::sfv(c.index, info));
    });
    add("writeSfv", [this](const Command &c) {
        const std::string &path = c.arg(0), &content = c.arg(1);
        checkPath(path);
        size_t slash = path.rfind('/');
        std::string name = nameOf(path);
        std::string file = _storage.find(slash == std::string::npos || slash == 0 ? "/" : path.substr(0, slash)) + "/"
                + name;
        Fd out(open(file.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0666));
        bool ok = bool(out);
        for (size_t done = 0; ok && done < content.size();) {
            ssize_t n = write(out.get(), content.data() + done, content.size() - done);
            ok = n > 0;
            done += ok ? size_t(n) : 0;
        }
        if (!ok) {
            throw SlaveError(ErrorKind::IO, "Unable to write " + path + ": " + errnoText(errno));
        }
        SfvInfo info = parseSfv(content);
        info.fileName = name;
        send(message::sfv(c.index, info));
    });

    _protocols.push_back("ZipscriptZipProtocol");
    add("zipCRC", [this](const Command &c) {
        bool ok = false;
        try {
            checkZip(_storage.find(c.arg(0)));
            ok = true;
        } catch (const std::exception &e) {
            logInfo("Zip " + c.arg(0) + " is not intact: " + e.what());
        }
        send(message::zipCrc(c.index, ok));
    });
    add("zipDiz", [this](const Command &c) {
        DizInfo info;
        try {
            info = readDiz(_storage.find(c.arg(0)));
        } catch (const std::exception &e) {
            logInfo("No diz from " + c.arg(0) + ": " + e.what());
        }
        send(message::diz(c.index, info));
    });
}

void Slave::registerMedia() {
    _protocols.push_back("ZipscriptMP3Protocol");
    add("mP3File", [this](const Command &c) {
        send(message::mp3(c.index, readMp3(_storage.find(c.arg(0)))));
    });
    _protocols.push_back("ZipscriptFlacProtocol");
    add("flacFile", [this](const Command &c) {
        send(message::flac(c.index, readFlac(_storage.find(c.arg(0)))));
    });
    _protocols.push_back("IMDBProtocol");
    add("iMDBFile", [this](const Command &c) {
        std::string nfo = readWholeFile(_storage.find(c.arg(0)), 32 << 20);
        send(message::imdb(c.index, nameOf(c.arg(0)), crc32(0, nfo.data(), nfo.size()), findImdbUrl(nfo)));
    });
    if (hasMediaInfo()) {
        _protocols.push_back("MediaInfoProtocol");
        add("mediaInfo", [this](const Command &c) {
            send(message::mediaInfo(c.index, readMediaInfo(_storage.find(c.arg(0)))));
        });
    } else {
        logWarn("The program mediainfo is missing or does not work: videos can't be checked");
    }
}

static int64_t sizeLimitOf(const Command &c) { // the arguments are a path and a maximum size
    if (c.args.size() != 2) {
        throw SlaveError(ErrorKind::IO, "Expected a path and a maximum size");
    }
    try {
        return parseLong(c.args[1]);
    } catch (const std::invalid_argument &) {
        throw SlaveError(ErrorKind::IO, "Invalid maximum size: " + c.args[1]);
    }
}

void Slave::registerSrr() {
    _protocols.push_back("SrrProtocol");
    add("srrRarHeaders", [this](const Command &c) {
        send(message::rarHeaders(c.index, readRarHeaders(_storage.findRegular(c.arg(0)))));
    });
    add("srrStoredFile", [this](const Command &c) {
        const int64_t limit = std::min<int64_t>(sizeLimitOf(c), 8 << 20);
        if (limit <= 0) {
            throw SlaveError(ErrorKind::IO, "Invalid maximum size: " + c.args[1]);
        }
        send(message::storedFile(c.index, readWholeFile(_storage.findRegular(c.args[0]), size_t(limit))));
    });
    add("srrSample", [this](const Command &c) {
        const int64_t limit = sizeLimitOf(c);
        send(message::sample(c.index, readSample(_storage.findRegular(c.args[0]), limit)));
    });
}

void Slave::registerSpeedTest() {
    Properties config;
    try {
        config = Properties::loadConfig("plugins/speedtest.net.slave.conf");
    } catch (const std::exception &e) {
        logInfo(std::string("Speed tests use their default settings: ") + e.what());
    }
    _protocols.push_back("SpeedTestProtocol");
    add("speedTest", [this, test = SpeedTest(config)](const Command &c) {
        std::vector<std::string> servers = split(c.arg(0), ' ');
        std::erase(servers, "");
        send(message::speedTest(c.index, test.run(servers)));
    });
    add("speedTestServers", [this](const Command &c) {
        int64_t limit = 5;
        try {
            limit = parseLong(trim(c.arg(0)));
        } catch (const std::invalid_argument &) {
        }
        send(message::speedTestServers(c.index, SpeedTest::nearestServers(limit)));
    });
}

// ---- transfers ----

void Slave::addTransfer(const std::string &commandIndex, Transfer::Connection connection) {
    auto t = std::make_shared<Transfer>(*this, std::move(connection));
    {
        std::lock_guard lock(_transfersMutex);
        _transfers[t->index()] = t;
    }
    send(message::transferStarted(commandIndex, t->port(), t->status()));
}

std::shared_ptr<Transfer> Slave::transfer(int32_t index) const {
    std::lock_guard lock(_transfersMutex);
    auto it = _transfers.find(index);
    return it == _transfers.end() ? nullptr : it->second;
}

void Slave::removeTransfer(int32_t index) {
    std::shared_ptr<Transfer> last; // destroyed after the lock is released
    std::lock_guard lock(_transfersMutex);
    auto it = _transfers.find(index);
    if (it != _transfers.end()) {
        last = std::move(it->second);
        _transfers.erase(it);
    }
}

std::shared_ptr<Transfer> Slave::uploadOf(const std::string &path) const {
    std::lock_guard lock(_transfersMutex);
    for (const auto &[index, t] : _transfers) {
        if (t->isUploadOf(path)) {
            return t;
        }
    }
    return nullptr;
}

void Slave::connectCommand(const Command &c) {
    const std::string &target = c.arg(0); // host:port, IPv6 addresses contain colons themselves
    size_t colon = target.rfind(':');
    if (colon == std::string::npos || colon == 0 || colon == target.size() - 1) {
        throw SlaveError(ErrorKind::IO, "Expected host:port, got " + target);
    }
    std::string host = target.substr(0, colon);
    if (host.front() == '[' && host.back() == ']') {
        host = host.substr(1, host.size() - 2);
    }
    int64_t port = 0;
    try {
        port = parseLong(target.substr(colon + 1));
    } catch (const std::invalid_argument &) {
    }
    if (port < 1 || port > 65535) {
        throw SlaveError(ErrorKind::IO, "Invalid port in " + target);
    }
    Transfer::Connection connection;
    connection.encrypted = c.arg(1) == "true";
    connection.tlsClient = c.arg(2) == "true";
    connection.address = Address::resolve(host);
    connection.port = uint16_t(port);
    addTransfer(c.index, std::move(connection));
}

void Slave::listenCommand(const Command &c) {
    std::vector<std::string> data = split(c.arg(0), ':'); // encrypted:tlsClient, and the address family since 5.0
    if (data.size() < 2) {
        throw SlaveError(ErrorKind::IO, "Invalid listen command");
    }
    std::optional<Address> bind = _dataBind.first();
    // One address in bind.ip is used for both families, as before bind.data.ip existed: a relay may translate
    if ((_dataBind.isList() || _dataBind.key() == "bind.data.ip") && data.size() > 2) {
        if (data[2] != "1" && data[2] != "2") {
            throw SlaveError(ErrorKind::IO, "Unknown address family in the listen command: " + data[2]);
        }
        bind = _dataBind.forFamily(data[2] == "2" ? AF_INET6 : AF_INET);
    }
    Transfer::Connection connection;
    connection.encrypted = data[0] == "true";
    connection.tlsClient = data[1] == "true";
    connection.listener = listenInRange(_minPort, _maxPort, _bufferSize, bind, connection.port);
    addTransfer(c.index, std::move(connection));
}

void Slave::transferCommand(const Command &c, bool upload) {
    int64_t position = parseArgument(c, 1);
    TransferStatus status;
    status.index = int32_t(parseArgument(c, 2));
    status.finished = true;
    const std::string &mask = c.arg(3), &path = c.arg(4);
    int64_t minSpeed = parseArgument(c, 5), maxSpeed = parseArgument(c, 6);
    std::shared_ptr<Transfer> t = transfer(status.index);
    send(message::done(c.index)); // the master goes on, and hears of the end of the transfer in a status
    std::optional<SlaveError> error;
    try {
        if (!t) {
            throw SlaveError(ErrorKind::IO, "Transfer " + std::to_string(status.index)
                    + " no longer exists on the slave");
        }
        send(message::transferStatus(upload ? t->receive(path, mask, minSpeed, maxSpeed)
                : t->send(path, position, mask, minSpeed, maxSpeed)));
        return;
    } catch (const SlaveError &e) {
        error = e;
    } catch (const std::exception &e) {
        error = SlaveError(ErrorKind::IO, e.what());
    }
    logWarn((upload ? "Upload of " : "Download of ") + path + " failed: " + error->what());
    try {
        send(message::transferError(status, *error));
    } catch (const std::exception &e) {
        logDebug(std::string("The error could not be sent: ") + e.what());
    }
}

void Slave::abortCommand(const Command &c) {
    if (std::shared_ptr<Transfer> t = transfer(int32_t(parseArgument(c, 0)))) {
        t->abort(c.arg(1));
        send(message::done(c.index));
    }
}

void Slave::expireListeners() {
    for (;;) {
        std::this_thread::sleep_for(std::chrono::seconds(1));
        std::vector<std::shared_ptr<Transfer>> all;
        {
            std::lock_guard lock(_transfersMutex);
            for (const auto &[index, t] : _transfers) {
                all.push_back(t);
            }
        }
        for (const auto &t : all) {
            t->expireIfUnused(std::chrono::seconds(_listenerTimeout));
        }
    }
}

// ---- remerge ----

void Slave::remergeCommand(const Command &c) {
    if (_remerging.exchange(true)) {
        throw SlaveError(ErrorKind::Other, "Already remerging");
    }
#ifdef __linux__
    setpriority(PRIO_PROCESS, id_t(syscall(SYS_gettid)), 10); // transfers go first
#endif
    try {
        remerge(c);
    } catch (...) {
        _remerging = false;
        throw;
    }
    _remerging = false;
    send(message::done(c.index));
}

void Slave::remerge(const Command &c) {
    const std::string &basePath = c.arg(0); // "/", or the directory of SITE REMERGE
    bool instantOnline = equalsIgnoreCase(c.arg(4), "true");
    bool partial = equalsIgnoreCase(c.arg(1), "true") && !_config.isTrue("ignore.partialremerge", false)
            && !instantOnline;
    int64_t cutoff = 0;
    std::string decision;
    if (partial) {
        cutoff = parseArgument(c, 2);
        if (cutoff != INT64_MIN) {
            cutoff += nowMillis() - parseArgument(c, 3); // the clocks may differ
        }
        time_t seconds = time_t(cutoff / 1000);
        char date[64] = "";
        tm local{};
        if (localtime_r(&seconds, &local)) {
            strftime(date, sizeof date, "%a %b %d %H:%M:%S %Z %Y", &local);
        }
        decision = "Instant online: disabled, Partial remerge: enabled. skipping all files last modified before "
                + std::string(date) + ".";
    } else if (instantOnline) {
        decision = "Instant online: enabled, Partial remerge: disabled. Remerging in background.";
    } else {
        decision = "Instant online: disabled, Partial remerge: disabled. Remerging in foreground.";
    }
    logInfo(decision);
    send(message::siteBot(decision));

    DirectoryTree tree;
    auto started = Clock::now();
    _storage.walk(basePath, tree, [] { return false; }, [this](const std::string &p) { send(message::siteBot(p)); });

    // The master needs every subdirectory before the listing of its parent: deepest first
    std::vector<std::pair<int64_t, DirectoryTree::const_iterator>> order;
    for (auto it = tree.cbegin(); it != tree.cend(); ++it) {
        order.emplace_back(std::count(it->first.begin(), it->first.end(), '/'), it);
    }
    std::sort(order.begin(), order.end(), [](const auto &a, const auto &b) {
        return a.first != b.first ? a.first > b.first : compareIgnoreCase(a.second->first, b.second->first) < 0;
    });
    if (tree.empty() && !partial) {
        send(message::remerge(basePath, {}, 0)); // no root has it: the master drops this slave from what it had there
    }
    for (const auto &[depth, it] : order) {
        const DirectoryContent &content = it->second;
        // The time of a directory says nothing about a file that was rewritten in place: both must be old
        if (partial && content.lastModified <= cutoff
                && std::all_of(content.entries.begin(), content.entries.end(),
                        [&](const auto &e) { return e.second.lastModified <= cutoff; })) {
            continue;
        }
        // Sorted by name, case-insensitive, directories and files mixed: the master walks its own listing alongside
        std::vector<RemoteInode> inodes;
        inodes.reserve(content.entries.size());
        for (const auto &[name, e] : content.entries) {
            inodes.push_back({name, e.directory, e.lastModified, e.length});
        }
        {
            std::unique_lock lock(_pauseMutex);
            _pauseChanged.wait(lock, [this] { return !_paused; });
        }
        send(message::remerge(it->first.empty() ? "/" : it->first, inodes, content.lastModified));
    }
    logInfo("Remerge of " + basePath + " done: " + std::to_string(tree.size()) + " directories in "
            + std::to_string(std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - started).count())
            + " ms");
}

} // namespace drftpd
