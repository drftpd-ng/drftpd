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
#include "slaves.h"

#include "connections.h"
#include "version.h"

#include <algorithm>
#include <cstring>
#include <filesystem>
#include <fcntl.h>
#include <future>
#include <openssl/ssl.h>
#include <unistd.h>

namespace fs = std::filesystem;

namespace drftpd {

namespace {

using java::ClassDesc;
using java::ValuePtr;

constexpr int HANDSHAKE_MILLIS = 10000;
constexpr int MAX_HANDSHAKES = 64;   // of connections whose slave is not known yet
constexpr size_t MAX_LATE_ANSWERS = 8;
constexpr int DELETE_MILLIS = 300000; // of a whole directory, maybe
constexpr const char *FINGERPRINT = "fingerprint", *PASV_ADDR = "pasv_addr", *PASV_ADDR6 = "pasv_addr6";

// ---- what goes to the slave ----

const ClassDesc STRINGS{"[Ljava.lang.String;", -5921575005990323385LL, java::SERIALIZABLE, {}, nullptr};
const ClassDesc COMMAND{"org.drftpd.common.network.AsyncCommand", 2801729705398184673LL, java::SERIALIZABLE,
        {{'L', "_index", "Ljava/lang/String;"}, {'L', "_name", "Ljava/lang/String;"}}, nullptr};
const ClassDesc COMMAND_WITH_ARGUMENTS{"org.drftpd.common.network.AsyncCommandArgument", 2937803123798047158LL,
        java::SERIALIZABLE, {{'[', "_args", "[Ljava/lang/String;"}}, &COMMAND};
const ClassDesc LIST{"java.util.ArrayList", 8683452581122892189LL, java::SERIALIZABLE | java::WRITE_METHOD,
        {{'I', "size", nullptr}}, nullptr};

std::string commandMessage(const std::string &index, const std::string &name, const std::vector<std::string> &args) {
    java::Writer w;
    w.object(args.empty() ? COMMAND : COMMAND_WITH_ARGUMENTS);
    w.string(index);
    w.string(name);
    if (!args.empty()) {
        w.array(STRINGS, int32_t(args.size()));
        for (const std::string &arg : args) {
            w.string(arg);
        }
    }
    return w.finish();
}

std::string listMessage(const std::vector<std::string> &items) {
    java::Writer w;
    w.object(LIST);
    w.int32(int32_t(items.size()));
    w.blockInt(int32_t(items.size()));
    for (const std::string &item : items) {
        w.string(item);
    }
    w.endBlockData();
    return w.finish();
}

// ---- what comes from it ----

ValuePtr objectOf(const ValuePtr &value, const char *field) {
    if (value) {
        auto it = value->fields.find(field);
        if (it != value->fields.end()) {
            return it->second;
        }
    }
    return nullptr;
}

std::string textOf(const ValuePtr &value, const char *field) {
    ValuePtr text = objectOf(value, field);
    return text && text->kind == java::Value::String ? text->text : "";
}

int64_t numberOf(const ValuePtr &value, const char *field) {
    if (value) {
        auto it = value->numbers.find(field);
        if (it != value->numbers.end()) {
            return it->second;
        }
    }
    return 0;
}

bool isA(const ValuePtr &value, const char *name) {
    return value->text == name || std::find(value->bases.begin(), value->bases.end(), name) != value->bases.end();
}

std::string simpleName(const ValuePtr &value) {
    return value->text.substr(value->text.rfind('.') + 1);
}

/** Without what could upset a terminal or a log. */
std::string cleaned(const std::string &text) {
    std::string out;
    for (char c : text) {
        bool good = isalnum(uint8_t(c)) || strchr(" ._+()-", c);
        out += c && good ? c : '?';
    }
    return trim(out.substr(0, 64));
}

// ---- addresses ----

/** "private", "loopback" and so on, or null for a public address. */
const char *nonPublicKind(const Address &a) {
    static const std::pair<const char *, const char *> ranges[] = {{"127.0.0.0/8", "loopback"}, {"::1/128", "loopback"},
            {"169.254.0.0/16", "link-local"}, {"fe80::/10", "link-local"}, {"10.0.0.0/8", "private"},
            {"172.16.0.0/12", "private"}, {"192.168.0.0/16", "private"}, {"fc00::/7", "private"},
            {"fec0::/10", "private"}, {"100.64.0.0/10", "shared"}};
    for (const auto &[range, kind] : ranges) {
        if (a.inNetwork(range)) {
            return kind;
        }
    }
    return nullptr;
}

bool isLoopback(const Address &a) {
    return a.inNetwork("127.0.0.0/8") || a.inNetwork("::1/128");
}

/** Whether clients could connect to it at all. */
bool isUsable(const Address &a) {
    for (const char *range : {"0.0.0.0/8", "224.0.0.0/3", "ff00::/8", "::ffff:0:0:0/96"}) {
        if (a.inNetwork(range)) {
            return false;
        }
    }
    return !a.isWildcard() && (isLoopback(a) || !a.inNetwork("::/96"));
}

} // namespace

// ---- SlaveConnection ----

namespace {
struct Limits { // ObjectLink needs it before the members of SlaveConnection exist
    java::Peer limits{"the slave", [](const std::string &) { return false; }, 2, 0, 4, 1024}; // for the name
};
} // namespace

class SlaveConnection : private Limits, public ObjectLink, public std::enable_shared_from_this<SlaveConnection> {
public:
    struct Pending {
        std::condition_variable answered;
        bool done = false, abandoned = false;
        ValuePtr answer;
    };
    using PendingPtr = std::shared_ptr<Pending>;

    SlaveConnection(Slaves &all, const std::shared_ptr<TlsContext> &tls, Fd fd, const Address &from)
        : ObjectLink(limits, HANDSHAKE_MILLIS), _all(all), _from(from) {
        _tls = tls;
        _fd = std::move(fd);
        _ssl = _tls->open(_fd.get(), false);
        whenIdle([start = Clock::now()] {
            if (Clock::now() - start > std::chrono::milliseconds(HANDSHAKE_MILLIS)) {
                throw NetError("The slave did not say its name in time");
            }
        });
        handshake("the slave", HANDSHAKE_MILLIS);
        _tls->checkPeer(_ssl, "the slave");
    }

    std::string readName() {
        send(java::STREAM_HEADER);
        readHeader();
        ValuePtr name = read();
        return name && name->kind == java::Value::String ? name->text : "";
    }

    int fd() const { return _fd.get(); }
    const Address &from() const { return _from; }
    std::string fingerprint() const { return certificateFingerprint(_ssl); }
    bool sharesKey() const { return _tls->sharesKeyWithPeer(_ssl); }
    void refuse() { send(commandMessage("", "error", {"Connection refused"})); }

    /** From here on the slave is trusted. */
    void introduce(const SlavePtr &slave, const std::vector<std::string> &protocols) {
        limits = java::FROM_SLAVE;
        whenIdle([this] { keepAlive(); });
        _slave = slave;
        setTimeout(timeout());
        tlsText = std::string(SSL_get_version(_ssl)) + " " + SSL_get_cipher_name(_ssl);
        send(listMessage(protocols));
        ValuePtr hello = read();
        if (!hello || hello->text != "org.drftpd.common.protocol.HandshakeWrapper") {
            throw java::ProtocolError("The slave did not answer the list of protocols");
        }
        version = cleaned(textOf(hello, "_drftpdVersion"));
        std::string commit = cleaned(textOf(hello, "_drftpdCommit"));
        runtime = cleaned(textOf(hello, "_javaVersion"));
        if (version != DRFTPD_VERSION) {
            logInfo("Slave " + slave->name() + " runs DrFTPD " + (version.empty() ? "unknown" : version)
                    + ", the master runs " + DRFTPD_VERSION);
        }
        version += version.empty() || commit.empty() ? "" : " (" + commit + ")";
        if (!numberOf(hello, "_status")) {
            std::string reason = textOf(objectOf(hello, "_exception"), "detailMessage");
            throw java::ProtocolError("The slave does not know a protocol that this master needs: " + cleaned(reason));
        }
        readDataAddresses(textOf(hello, "_dataAddresses"));
    }

    void start() {
        auto self = shared_from_this();
        _all.spawn([self] { self->readLoop(); });
        _all.spawn([self] { self->workLoop(); });
    }

    // ---- requests ----

    PendingPtr ask(const std::string &name, const std::vector<std::string> &args) {
        auto pending = std::make_shared<Pending>();
        std::string index;
        {
            std::unique_lock lock(_mutex);
            if (!_indexFree.wait_for(lock, std::chrono::milliseconds(timeout()),
                                     [&] { return _ended || !_indexes.empty(); })) {
                lock.unlock();
                end("All requests are waiting for an answer");
                throw gone();
            }
            if (_ended) {
                throw gone();
            }
            index = _indexes.back();
            _indexes.pop_back();
            _pending[index] = pending;
        }
        sendCommand(index, name, args);
        return pending;
    }

    /** A slave that does not answer in time is taken offline, unless keepOnline says that it may take long. */
    ValuePtr wait(const PendingPtr &pending, int64_t millis, bool keepOnline = false) {
        std::unique_lock lock(_mutex);
        if (!pending->answered.wait_for(lock, std::chrono::milliseconds(millis),
                                        [&] { return pending->done || _ended; })) {
            if (keepOnline && _late < MAX_LATE_ANSWERS) {
                _late++;
                pending->abandoned = true;
                throw SlaveFailure(SlaveFailure::TimedOut, "Slave " + name() + " takes too long to answer");
            }
            lock.unlock();
            end("Slave has taken too long to answer");
            throw gone();
        }
        if (!pending->done) {
            throw gone();
        }
        ValuePtr answer = pending->answer;
        lock.unlock();
        check(answer, keepOnline);
        return answer;
    }

    ValuePtr request(const std::string &name, const std::vector<std::string> &args, bool keepOnline = false) {
        return wait(ask(name, args), timeout(), keepOnline);
    }

    void sendCommand(const std::string &index, const std::string &name, const std::vector<std::string> &args) {
        try {
            send(commandMessage(index, name, args));
            _lastSent = Clock::now();
        } catch (const NetError &e) {
            end(e.what());
            throw gone();
        }
    }

    std::shared_ptr<SlaveTransfer> transferOf(const ValuePtr &answer) {
        int index = int(numberOf(objectOf(objectOf(answer, "_ci"), "_transferIndex"), "_index"));
        std::lock_guard lock(_mutex);
        auto it = _transfers.find(index);
        if (it == _transfers.end()) {
            throw SlaveFailure(SlaveFailure::Failed, "The transfer has ended already");
        }
        return it->second;
    }

    void remerge(const std::string &path) {
        std::future<void> done;
        {
            std::lock_guard lock(_mutex);
            if (_ended) {
                throw gone();
            }
            _jobs.push_back({path, {}});
            done = _jobs.back().done.get_future();
        }
        _work.notify_all();
        try {
            done.get();
        } catch (const std::future_error &) {
            throw gone();
        }
    }

    /** There may be something in the queue of the slave. */
    void wakeWorker() {
        { std::lock_guard lock(_mutex); }
        _work.notify_all();
    }

    void end(const std::string &reason) {
        std::map<int, std::shared_ptr<SlaveTransfer>> transfers;
        bool wasAvailable;
        {
            std::lock_guard lock(_mutex);
            if (_ended) {
                return;
            }
            _ended = true;
            wasAvailable = available;
            available = false;
            transfers.swap(_transfers);
            for (auto &[index, pending] : _pending) {
                pending->answered.notify_all();
            }
        }
        if (paused.exchange(false)) {
            try {
                send(commandMessage("remergeResume", "remergeResume", {}));
            } catch (const std::exception &) {
            }
        }
        close();
        _indexFree.notify_all();
        _work.notify_all();
        logInfo("Slave " + name() + " went offline: " + reason);
        {
            std::lock_guard lock(_slave->_mutex);
            if (_slave->_connection.get() == this) {
                _slave->_connection = nullptr;
            }
        }
        _slave->setProperty("lastOnline", std::to_string(nowMillis()));
        for (auto &[index, transfer] : transfers) {
            SlaveTransfer::Status status = transfer->status();
            status.finished = status.failed = true;
            status.error = "Slave is offline";
            transfer->update(status);
        }
        _all.announce(wasAvailable ? SlaveEvent::Offline : SlaveEvent::Message, name(), reason);
    }

    // ---- state ----

    std::optional<SlaveStatus> status() {
        std::lock_guard lock(_mutex);
        if (!_knowsDisk) {
            return std::nullopt;
        }
        SlaveStatus status = _disk;
        for (auto &[index, transfer] : _transfers) {
            if (transfer->direction() == Direction::Upload) {
                status.uploads++;
                status.uploadSpeed += transfer->status().speed();
            } else if (transfer->direction() == Direction::Download) {
                status.downloads++;
                status.downloadSpeed += transfer->status().speed();
            }
        }
        return status;
    }

    std::vector<std::shared_ptr<SlaveTransfer>> transfers() {
        std::lock_guard lock(_mutex);
        std::vector<std::shared_ptr<SlaveTransfer>> all;
        for (auto &[index, transfer] : _transfers) {
            all.push_back(transfer);
        }
        return all;
    }

    size_t queueSize() {
        std::lock_guard lock(_mutex);
        return _listings.size();
    }

    int64_t timeout() const {
        try {
            return std::max<int64_t>(1000, parseLong(_slave->property("timeout", "60000")));
        } catch (const std::invalid_argument &) {
            return 60000;
        }
    }

    /** The address that the slave has for data connections, when clients can reach it. */
    std::optional<Address> dataAddress(int family) const {
        for (const Address &a : _dataAddresses) {
            if (a.family() == family) {
                bool reachable = !nonPublicKind(a)
                        || (nonPublicKind(_from) && (!isLoopback(a) || isLoopback(_from)));
                return reachable ? std::optional(a) : std::nullopt;
            }
        }
        return std::nullopt;
    }
    bool hasDataAddress(int family) const {
        return std::any_of(_dataAddresses.begin(), _dataAddresses.end(),
                           [&](const Address &a) { return a.family() == family; });
    }

    std::atomic<bool> available{false}, remerging{true}, tlsReady{false}, paused{false};
    std::string version, runtime, tlsText;

private:
    struct Job {
        std::string path;
        std::promise<void> done;
    };

    const std::string &name() const { return _slave->name(); }
    SlaveUnavailable gone() const { return SlaveUnavailable("Slave " + name() + " went offline"); }

    void check(const ValuePtr &answer, bool keepOnline) {
        if (answer->text != "org.drftpd.common.exceptions.AsyncResponseException") {
            return;
        }
        ValuePtr error = objectOf(answer, "_t");
        if (!error) {
            throw SlaveFailure(SlaveFailure::Failed, "Unknown error of slave " + name());
        }
        std::string message = textOf(error, "detailMessage");
        message = message.empty() ? simpleName(error) : message;
        if (isA(error, "java.io.IOException")) {
            bool missing = isA(error, "java.io.FileNotFoundException") || isA(error, "java.nio.file.NoSuchFileException");
            throw SlaveFailure(missing ? SlaveFailure::NotFound : SlaveFailure::Failed, message);
        }
        if (keepOnline && isA(error, "java.lang.UnsupportedOperationException")) {
            throw SlaveFailure(SlaveFailure::Unsupported, message);
        }
        end("Error on the slave: " + simpleName(error) + ": " + message);
        throw gone();
    }

    void readDataAddresses(const std::string &text) {
        if (text.empty()) {
            return;
        }
        std::vector<std::string> parts = split(text, ',');
        std::vector<Address> addresses;
        for (const std::string &part : parts) {
            std::optional<Address> address = Address::parse(part);
            if (!address || !isUsable(*address) || parts.size() > 16) {
                logWarn("Slave " + name() + " sent a list of data addresses that can not be used, it is ignored");
                return;
            }
            addresses.push_back(*address);
        }
        _dataAddresses = addresses;
    }

    // ---- the thread that reads ----

    void readLoop() {
        try {
            for (;;) {
                ValuePtr answer = read();
                _lastReceived = Clock::now();
                if (answer && answer->kind == java::Value::Object) {
                    handle(answer);
                }
                keepAlive();
            }
        } catch (const std::exception &e) {
            end(e.what());
        }
    }

    /** The slave ends the connection when it hears nothing for too long, and so does the master. */
    void keepAlive() {
        auto now = Clock::now();
        auto half = std::chrono::milliseconds(timeout() / 2);
        if ((now - _lastReceived > half || now - _lastSent.load() > half) && now - _lastPing > half) {
            _lastPing = now;
            ask("ping", {}); // the answer is of no interest
        }
    }

    void handle(const ValuePtr &answer) {
        std::string index = textOf(answer, "_index");
        if (index == "TransferStatus") {
            handleTransferStatus(objectOf(answer, "_ts"));
            return;
        }
        if (index == "Remerge") {
            size_t size;
            {
                std::lock_guard lock(_mutex);
                _listings.push_back(answer);
                size = _listings.size();
            }
            _work.notify_all();
            if (size > _all._pauseThreshold && !paused.exchange(true)) {
                sendCommand("remergePause", "remergePause", {});
            }
            return;
        }
        if (index == "DiskStatus") {
            ValuePtr status = objectOf(answer, "_status");
            std::lock_guard lock(_mutex);
            _disk.free = numberOf(status, "_free");
            _disk.total = numberOf(status, "_total");
            _knowsDisk = true;
            return;
        }
        if (index == "SiteBotMessage") {
            _all.announce(SlaveEvent::Message, name(), textOf(answer, "_message"));
            return;
        }
        if (ValuePtr info = objectOf(answer, "_ci")) {
            int number = int(numberOf(objectOf(info, "_transferIndex"), "_index"));
            auto transfer = std::make_shared<SlaveTransfer>(shared_from_this(), name(), number,
                                                            uint16_t(numberOf(info, "_port")));
            std::lock_guard lock(_mutex);
            if (!_ended) {
                _transfers[number] = transfer;
            }
        }
        {
            std::lock_guard lock(_mutex);
            auto it = _pending.find(index);
            if (it == _pending.end()) {
                return;
            }
            it->second->answer = answer;
            it->second->done = true;
            _late -= it->second->abandoned;
            it->second->answered.notify_all();
            _pending.erase(it);
            _indexes.push_back(index);
        }
        _indexFree.notify_one();
        _work.notify_all();
    }

    void handleTransferStatus(const ValuePtr &value) {
        SlaveTransfer::Status status;
        status.checksum = numberOf(value, "_checksum");
        status.elapsed = numberOf(value, "_elapsed");
        status.transferred = numberOf(value, "_transfered");
        status.finished = numberOf(value, "_isFinished");
        if (ValuePtr error = objectOf(value, "_throwable")) {
            status.finished = status.failed = true;
            status.error = textOf(error, "detailMessage");
            std::string type = simpleName(error);
            status.isSlow = type == "TransferSlowException";
            status.isDenied = type == "TransferDeniedException";
            status.error = status.error.empty() ? type : status.error;
        }
        int number = int(numberOf(objectOf(value, "_transferIndex"), "_index"));
        std::shared_ptr<SlaveTransfer> transfer;
        {
            std::lock_guard lock(_mutex);
            auto it = _transfers.find(number);
            if (it == _transfers.end()) {
                return;
            }
            transfer = it->second;
            if (status.finished) {
                _transfers.erase(it);
            }
        }
        if (transfer->update(status) && status.finished) {
            std::lock_guard lock(_slave->_mutex);
            if (transfer->direction() != Direction::Unknown) {
                (transfer->isUpload() ? _slave->_received : _slave->_sent).add(status.transferred, 0, 0);
                _slave->changed();
            }
        }
    }

    // ---- the thread that brings the site up to date with the slave ----

    void workLoop() {
        try {
            runQueue();
            tlsReady = numberOf(request("checkSSL", {}), "_sslCheck");
            firstRemerge();
            std::unique_lock lock(_mutex);
            for (;;) {
                _work.wait(lock, [&] { return _ended || !_jobs.empty() || !_listings.empty() || hasQueue(); });
                if (_ended) {
                    break;
                }
                if (hasQueue()) {
                    lock.unlock();
                    runQueue();
                } else if (_jobs.empty()) { // late, after a remerge that failed
                    _listings.pop_front();
                    continue;
                } else {
                    Job job = std::move(_jobs.front());
                    _jobs.pop_front();
                    lock.unlock();
                    try {
                        readFiles(job.path, {"false", "0", "0", "false"});
                        remerging = false;
                        job.done.set_value();
                        readChecksums();
                    } catch (const SlaveFailure &) {
                        remerging = false;
                        job.done.set_exception(std::current_exception());
                    }
                }
                lock.lock();
            }
        } catch (const SlaveUnavailable &) {
        } catch (const std::exception &e) {
            end(e.what());
        }
        std::lock_guard lock(_mutex);
        _jobs.clear(); // whoever waits for them is told
    }

    bool hasQueue() const {
        std::lock_guard lock(_slave->_mutex);
        return !_slave->_queue.empty();
    }

    /** What happened on the site while the slave was offline. An operation leaves the queue when it is done. */
    void runQueue() {
        for (;;) {
            Slave::Operation next;
            {
                std::lock_guard lock(_slave->_mutex);
                if (_slave->_queue.empty()) {
                    return;
                }
                next = _slave->_queue.front();
            }
            try {
                if (next.to.empty()) {
                    wait(ask("delete", {next.from}), DELETE_MILLIS);
                } else {
                    request("rename", {next.from, parentOf(next.to), nameOf(next.to)});
                }
            } catch (const SlaveFailure &e) {
                if (e.kind != SlaveFailure::NotFound) {
                    logError("Slave " + name() + " could not " + (next.to.empty() ? "delete " : "rename ") + next.from
                            + ": " + e.what());
                }
            }
            std::lock_guard lock(_slave->_mutex);
            _slave->_queue.pop_front();
            _slave->changed();
        }
    }

    void firstRemerge() {
        const std::string mode = trim(_all._config.get("partial.remerge.mode", "off"));
        bool instant = equalsIgnoreCase(mode, "instant");
        std::vector<std::string> how{"false", "0", "0", instant ? "true" : "false"};
        for (auto [name, key] : {std::pair("connect", "lastConnect"), std::pair("disconnect", "lastOnline")}) {
            if (equalsIgnoreCase(mode, name)) {
                std::string since = _slave->property(key);
                if (since.empty()) {
                    logInfo("Slave " + this->name() + " has no " + key + " yet, all its files are read this time");
                } else {
                    how = {"true", since, std::to_string(nowMillis()), "false"};
                }
            }
        }
        if (instant) {
            makeAvailable();
        }
        readFiles("/", how);
        remerging = false;
        _slave->setProperty("lastConnect", std::to_string(nowMillis()));
        if (instant) {
            _all.announce(SlaveEvent::Message, name(), "Remerge finished");
        } else {
            makeAvailable();
        }
        readChecksums();
    }

    void makeAvailable() {
        {
            std::lock_guard lock(_mutex);
            if (_ended) {
                throw gone();
            }
            available = true;
        }
        logInfo("Slave " + name() + " is available");
        _all.announce(SlaveEvent::Online, name(), "");
    }

    void readFiles(const std::string &path, std::vector<std::string> how) {
        remerging = true;
        struct Mark { // files that change while the slave sends its lists are left alone
            Vfs &vfs;
            const std::string &slave;
            int64_t startedAt = vfs.remergeStarted(slave);
            ~Mark() { vfs.remergeEnded(slave); }
        } mark{_all._vfs, name()};
        how.insert(how.begin(), path);
        auto begin = Clock::now();
        PendingPtr pending = ask("remerge", how);
        size_t directories = 0;
        for (;;) {
            ValuePtr listing;
            size_t left = 0;
            {
                std::unique_lock lock(_mutex);
                _work.wait(lock, [&] { return _ended || !_listings.empty() || pending->done; });
                if (_ended) {
                    throw gone();
                }
                if (!_listings.empty()) {
                    listing = std::move(_listings.front());
                    _listings.pop_front();
                    left = _listings.size();
                }
            }
            if (left <= _all._resumeThreshold && paused.exchange(false)) {
                sendCommand("remergeResume", "remergeResume", {});
            }
            if (!listing) {
                break;
            }
            merge(listing, mark.startedAt);
            directories++;
        }
        check(pending->answer, true);
        auto millis = std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - begin).count();
        logInfo("Read " + std::to_string(directories) + " directories of slave " + name() + " in "
                + std::to_string(millis) + " ms");
    }

    void merge(const ValuePtr &listing, int64_t startedAt) {
        std::vector<Vfs::RemoteFile> files;
        if (ValuePtr inodes = objectOf(listing, "_inodes")) {
            for (const ValuePtr &inode : inodes->items) {
                files.push_back({textOf(inode, "_filename"), numberOf(inode, "_isDirectory") != 0,
                                 numberOf(inode, "_length"), numberOf(inode, "_lastModified")});
            }
        }
        std::string path = textOf(listing, "_path");
        Vfs::RemergeResult result = _all._vfs.remerge(path, files, numberOf(listing, "_lastModified"), name(), startedAt,
                                                      _all._wantChecksums);
        for (const std::string &collision : result.collisions) {
            auto file = std::find_if(files.begin(), files.end(), [&](const auto &f) { return f.name == collision; });
            if (file != files.end()) {
                resolveCollision(path, *file);
            }
        }
        std::move(result.withoutChecksum.begin(), result.withoutChecksum.end(), std::back_inserter(_withoutChecksum));
    }

    /** The name is taken on the site by something else than this file. */
    void resolveCollision(const std::string &directory, const Vfs::RemoteFile &file) {
        std::string path = joinPath(directory, file.name);
        try {
            if (_all._deleteCollisions) {
                logWarn("Slave " + name() + " has another file as " + path + ", deleting it there");
                wait(ask("delete", {path}), DELETE_MILLIS);
                return;
            }
            std::string newName = file.name + ".collision." + name();
            logWarn("Slave " + name() + " has another file as " + path + ", renaming it there to " + newName);
            request("rename", {path, directory, newName});
            _all._vfs.addCollision(joinPath(directory, newName), file, name());
        } catch (const SlaveFailure &e) {
            logError("Could not solve the collision of " + path + " on slave " + name() + ": " + e.what());
        } catch (const VfsError &e) {
            logError("Could not solve the collision of " + path + " on slave " + name() + ": " + e.what());
        }
    }

    void readChecksums() {
        for (const std::string &path : std::exchange(_withoutChecksum, {})) {
            try {
                _all._vfs.setChecksum(path, numberOf(request("checksum", {path}, true), "_checksum"));
            } catch (const SlaveFailure &e) {
                logWarn("No checksum of " + path + " from slave " + name() + ": " + e.what());
            } catch (const VfsError &) { // deleted in the meantime
            }
        }
    }

    static std::vector<std::string> allIndexes() {
        std::vector<std::string> indexes;
        for (int i = 255; i >= 0; i--) {
            char text[8];
            snprintf(text, sizeof text, "%02x", i);
            indexes.push_back(text);
        }
        return indexes;
    }

    Slaves &_all;
    const Address _from;
    SlavePtr _slave;
    std::vector<Address> _dataAddresses;
    std::vector<std::string> _withoutChecksum;
    Clock::time_point _lastReceived = Clock::now(), _lastPing{};
    std::atomic<Clock::time_point> _lastSent{Clock::now()};

    std::mutex _mutex;
    bool _ended = false;
    std::vector<std::string> _indexes = allIndexes();
    std::condition_variable _indexFree;
    std::map<std::string, PendingPtr> _pending;
    size_t _late = 0;
    std::map<int, std::shared_ptr<SlaveTransfer>> _transfers;
    SlaveStatus _disk;
    bool _knowsDisk = false;
    std::condition_variable _work;
    std::deque<ValuePtr> _listings;
    std::deque<Job> _jobs;
};

// ---- SlaveTransfer ----

SlaveTransfer::SlaveTransfer(const std::shared_ptr<SlaveConnection> &slave, std::string slaveName, int index,
                             uint16_t port)
    : _slave(slave), _slaveName(std::move(slaveName)), _index(index), _port(port) {
    int ends[2];
    if (pipe(ends) != 0) {
        throw std::runtime_error("pipe: " + errnoText(errno));
    }
    for (int i = 0; i < 2; i++) {
        _ended[i].reset(ends[i]);
        fcntl(ends[i], F_SETFD, FD_CLOEXEC);
    }
}

std::string SlaveTransfer::path() const {
    std::lock_guard lock(_mutex);
    return _path;
}

SlaveTransfer::Status SlaveTransfer::status() const {
    std::lock_guard lock(_mutex);
    return _status;
}

bool SlaveTransfer::update(const Status &status) {
    std::lock_guard lock(_mutex);
    if (_status.finished) {
        return false;
    }
    _status = status;
    if (status.finished) {
        _ended[1].reset(); // the reading end sees the end of the pipe
    }
    return true;
}

void SlaveTransfer::start(Direction direction, const std::string &path, char type, int64_t position,
                          const std::string &from, int64_t minSpeed, int64_t maxSpeed) {
    auto slave = _slave.lock();
    if (!slave) {
        throw SlaveUnavailable("Slave " + _slaveName + " is offline");
    }
    {
        std::lock_guard lock(_mutex);
        _path = path;
        _direction = direction;
    }
    slave->request(direction == Direction::Upload ? "receive" : "send",
                   {std::string(1, type), std::to_string(position), std::to_string(_index), from, path,
                    std::to_string(minSpeed), std::to_string(maxSpeed)});
}

void SlaveTransfer::abort(const std::string &reason) {
    auto slave = _slave.lock();
    if (slave && !status().finished) {
        try {
            slave->sendCommand("abort", "abort", {std::to_string(_index), reason});
        } catch (const SlaveUnavailable &) { // which ended the transfer
        }
    }
}

void SlaveStatus::add(const SlaveStatus &o) {
    free += o.free;
    total += o.total;
    uploads += o.uploads;
    downloads += o.downloads;
    uploadSpeed += o.uploadSpeed;
    downloadSpeed += o.downloadSpeed;
}

// ---- Slave ----

std::shared_ptr<SlaveConnection> Slave::connection() const {
    std::lock_guard lock(_mutex);
    return _connection;
}

std::shared_ptr<SlaveConnection> Slave::online() const {
    auto c = connection();
    if (!c) {
        throw SlaveUnavailable("Slave " + _name + " is offline");
    }
    return c;
}

std::shared_ptr<SlaveConnection> Slave::available() const {
    auto c = online();
    if (!c->available) {
        throw SlaveUnavailable("Slave " + _name + " is not available yet");
    }
    return c;
}

bool Slave::isAvailable() const {
    auto c = connection();
    return c && c->available;
}

bool Slave::isRemerging() const {
    auto c = connection();
    return c && c->remerging;
}

std::vector<HostMask> Slave::masks() const {
    std::lock_guard lock(_mutex);
    return _masks;
}

bool Slave::addMask(const HostMask &mask) {
    std::lock_guard lock(_mutex);
    if (std::find(_masks.begin(), _masks.end(), mask) != _masks.end()) {
        return false;
    }
    _masks.push_back(mask);
    changed();
    return true;
}

bool Slave::removeMask(const HostMask &mask) {
    std::lock_guard lock(_mutex);
    changed();
    return std::erase(_masks, mask) > 0;
}

std::string Slave::property(const std::string &key, const std::string &fallback) const {
    std::lock_guard lock(_mutex);
    for (const auto &[name, value] : _properties) {
        if (name == key) {
            return value;
        }
    }
    return fallback;
}

std::vector<Slave::Property> Slave::properties() const {
    std::lock_guard lock(_mutex);
    return _properties;
}

void Slave::setProperty(const std::string &key, const std::string &value) {
    std::lock_guard lock(_mutex);
    changed();
    for (auto &[name, old] : _properties) {
        if (name == key) {
            old = value;
            return;
        }
    }
    _properties.emplace_back(key, value);
}

bool Slave::removeProperty(const std::string &key) {
    std::lock_guard lock(_mutex);
    changed();
    return std::erase_if(_properties, [&](const Property &p) { return p.first == key; }) > 0;
}

bool Slave::hasKeyword(const std::string &keyword) const {
    for (const std::string &word : split(property("keywords"), ' ')) {
        if (word == keyword) {
            return true;
        }
    }
    return false;
}

std::optional<SlaveStatus> Slave::status() const {
    auto c = connection();
    return c ? c->status() : std::nullopt;
}

std::vector<std::shared_ptr<SlaveTransfer>> Slave::transfers() const {
    auto c = connection();
    return c ? c->transfers() : std::vector<std::shared_ptr<SlaveTransfer>>();
}

TransferCounts Slave::received() const {
    std::lock_guard lock(_mutex);
    return _received;
}

TransferCounts Slave::sent() const {
    std::lock_guard lock(_mutex);
    return _sent;
}

int64_t Slave::lastTransfer(Direction direction) const {
    std::lock_guard lock(_mutex);
    return direction == Direction::Upload ? _lastUpload
            : direction == Direction::Download ? _lastDownload : std::max(_lastUpload, _lastDownload);
}

void Slave::setLastTransfer(Direction direction, int64_t time) {
    std::lock_guard lock(_mutex);
    (direction == Direction::Upload ? _lastUpload : _lastDownload) = time;
}

int64_t Slave::lastOnline() const {
    try {
        return isOnline() ? nowMillis() : parseLong(property("lastOnline", "0"));
    } catch (const std::invalid_argument &) {
        return 0;
    }
}

size_t Slave::renameQueueSize() const {
    std::lock_guard lock(_mutex);
    return _queue.size();
}

size_t Slave::remergeQueueSize() const {
    auto c = connection();
    return c ? c->queueSize() : 0;
}

std::string Slave::address() const {
    auto c = connection();
    return c ? c->from().text() : "";
}

std::string Slave::version() const {
    auto c = connection();
    return c && !c->version.empty() ? c->version : "unknown";
}

std::string Slave::runtime() const {
    auto c = connection();
    return c && !c->runtime.empty() ? c->runtime : "unknown";
}

std::string Slave::tlsText() const {
    auto c = connection();
    return c ? c->tlsText : "";
}

void Slave::shutdown() {
    if (auto c = connection()) {
        try {
            c->sendCommand("shutdown", "shutdown", {});
        } catch (const SlaveUnavailable &) { // it is ending already
        }
        c->end("The slave was told to stop");
    }
}

std::string Slave::fingerprint() const {
    auto c = connection();
    return c ? c->fingerprint() : "";
}

std::string Slave::passiveAddressSource() const {
    auto c = connection();
    return !trim(property(PASV_ADDR)).empty() ? "pasv_addr"
            : c && c->dataAddress(AF_INET) ? "bind.data.ip of the slave" : "address the slave connected from";
}

std::optional<Address> Slave::passiveAddress(int family) const {
    auto c = connection();
    if (!c) {
        return std::nullopt;
    }
    if (family == AF_INET6) {
        std::optional<Address> configured = Address::parse(trim(property(PASV_ADDR6)));
        if (configured && configured->isV6() && isUsable(*configured)) {
            return configured;
        }
    }
    std::string configured = trim(property(PASV_ADDR));
    std::optional<Address> address = c->from();
    if (!configured.empty()) {
        try {
            address = Address::resolve(configured);
        } catch (const NetError &e) {
            logError("pasv_addr of slave " + _name + ": " + e.what());
            return std::nullopt;
        }
    } else if (std::optional<Address> data = c->dataAddress(family)) {
        return data;
    } else if (family == AF_INET6 && c->dataAddress(AF_INET) && !c->hasDataAddress(AF_INET6)) {
        return std::nullopt; // it does not listen there
    }
    return address->family() == family ? address : std::nullopt;
}

std::shared_ptr<SlaveTransfer> Slave::listen(bool encrypted, bool tlsClient, int family) {
    auto c = available();
    if (encrypted && !c->tlsReady) {
        throw SlaveFailure(SlaveFailure::Failed, "The transfer needed SSL but '" + _name + "' doesn't support it");
    }
    std::string how = std::string(encrypted ? "true" : "false") + ":" + (tlsClient ? "true" : "false");
    how += family == AF_INET ? ":1" : family == AF_INET6 ? ":2" : "";
    return c->transferOf(c->request("listen", {how}));
}

std::shared_ptr<SlaveTransfer> Slave::connect(const Address &to, uint16_t port, bool encrypted, bool tlsClient) {
    auto c = available();
    if (encrypted && !c->tlsReady) {
        throw SlaveFailure(SlaveFailure::Failed,
                           "Encryption was requested but '" + _name + "' doesn't support it");
    }
    return c->transferOf(c->request("connect", {to.longText() + ":" + std::to_string(port),
                                                encrypted ? "true" : "false", tlsClient ? "true" : "false"}));
}

bool Slave::isTlsReady() const {
    auto c = connection();
    return c && c->tlsReady;
}

int64_t Slave::checksum(const std::string &path) {
    return numberOf(available()->request("checksum", {path}, true), "_checksum");
}

java::ValuePtr Slave::systemInfo() {
    return objectOf(online()->request("sysinfo", {}, true), "_systemInfo");
}

java::ValuePtr Slave::request(const std::string &name, const std::vector<std::string> &args) {
    return online()->request(name, args, true);
}

void Slave::remerge(const std::string &path) {
    available()->remerge(path);
}

void Slave::setOffline(const std::string &reason) {
    if (auto c = connection()) {
        c->end(reason);
    }
}

std::function<void()> Slave::renameOrDelete(const std::string &from, const std::string &to) {
    std::shared_ptr<SlaveConnection> c;
    auto queue = [this, from, to] { // with _mutex held
        _queue.push_back({from, to});
        changed();
    };
    {
        std::lock_guard lock(_mutex);
        c = _connection;
        if (!c || !_queue.empty()) { // in the order in which it happened
            queue();
            if (!c) {
                return [] {};
            }
        }
    }
    if (std::lock_guard lock(_mutex); !_queue.empty()) {
        return [c] { c->wakeWorker(); };
    }
    auto failed = [self = shared_from_this(), queue] {
        std::shared_ptr<SlaveConnection> now;
        {
            std::lock_guard lock(self->_mutex);
            queue();
            now = self->_connection;
        }
        if (now) { // it is back already
            now->wakeWorker();
        }
    };
    SlaveConnection::PendingPtr pending;
    try {
        pending = to.empty() ? c->ask("delete", {from}) : c->ask("rename", {from, parentOf(to), nameOf(to)});
    } catch (const SlaveUnavailable &) {
        return failed;
    }
    return [this, c, pending, failed, from, to] {
        try {
            c->wait(pending, to.empty() ? DELETE_MILLIS : c->timeout());
        } catch (const SlaveUnavailable &) {
            failed();
        } catch (const SlaveFailure &e) {
            if (e.kind == SlaveFailure::NotFound) {
                return;
            }
            logError("Slave " + _name + " could not " + (to.empty() ? "delete " : "rename ") + from + ": " + e.what());
            if (!to.empty()) { // it has another name there than on the site: the remerge after a reconnect repairs that
                c->end("Could not rename " + from + ": " + e.what());
            }
        }
    };
}

void Slave::read(const Json &json) {
    _masks = HostMask::listFromJson(json.at("_ipMasks"));
    for (const auto &[key, value] : json.at("_keysAndValues").members()) {
        if (key.empty() || key[0] != '@') {
            _properties.emplace_back(key, value.text());
        }
    }
    for (const Json &item : json.at("_renameQueue").items()) {
        _queue.push_back({item.string("_source"), item.string("_destination")});
    }
    _sent.read(json, "_uploaded");
    _received.read(json, "_downloaded");
}

Json Slave::toJson() const {
    Json json = Json::object("org.drftpd.master.slavemanagement.RemoteSlave");
    json.set("_name", _name);
    json.set("_ipMasks", HostMask::listToJson(_masks));
    Json properties = Json::object("java.util.Properties");
    for (const auto &[key, value] : _properties) {
        properties.set(key, value);
    }
    json.set("_keysAndValues", std::move(properties));
    std::vector<Json> queue;
    for (const Operation &operation : _queue) {
        Json item = Json::object("org.drftpd.master.slavemanagement.QueuedOperation");
        item.set("_source", operation.from);
        item.set("_destination", operation.to.empty() ? Json() : Json(operation.to));
        queue.push_back(std::move(item));
    }
    json.set("_renameQueue", Json::collection("java.util.concurrent.ConcurrentLinkedDeque", std::move(queue)));
    writeCounts(json, _sent, _received);
    return json;
}

void Slave::save() {
    std::lock_guard saving(_saveMutex);
    std::string text;
    {
        std::lock_guard lock(_mutex);
        if (!_dirty || _removed) {
            return;
        }
        text = toJson().print();
        _dirty = false;
    }
    try {
        replaceFile(_all.fileOf(_name), text);
    } catch (const std::exception &e) {
        logError("Could not save slave " + _name + ": " + e.what());
        std::lock_guard lock(_mutex);
        _dirty = true;
    }
}

// ---- Slaves ----

Slaves::Slaves(const std::string &userdata, Vfs &vfs, const Properties &config)
    : _directory(userdata + "/slaves"), _vfs(vfs), _config(config), _listeners(std::make_unique<Listeners>()) {
    auto number = [&](const char *key, const char *fallback) { return parseLong(config.get(key, fallback)); };
    _pauseThreshold = size_t(number("remerge.pause.threshold", "250"));
    _resumeThreshold = size_t(number("remerge.resume.threshold", "50"));
    _identTimeout = int(number("ident.lookup.timeout", "2000"));
    _wantChecksums = config.isTrue("enableremergechecksums", false);
    _deleteCollisions = config.isTrue("delete.collision.files", false);
    _tls = TlsContext::forSlaveLinks(config);
    fs::create_directories(_directory);
    for (const auto &file : fs::directory_iterator(_directory)) {
        std::string name = file.path().stem().string();
        if (file.path().extension() == ".xml") {
            logError(file.path().string() + " is of DrFTPD 3: start DrFTPD 5.0 once to convert it");
        }
        if (file.path().extension() != ".json" || !isValidName(name)) {
            continue;
        }
        try {
            Json json = Json::parse(readFile(file.path().string()));
            if (json.string("_name") != name) {
                throw std::runtime_error("it is the file of slave '" + json.string("_name") + "'");
            }
            auto slave = std::make_shared<Slave>(*this, name);
            slave->read(json);
            _slaves[name] = slave;
        } catch (const std::exception &e) {
            throw std::runtime_error("Error loading " + file.path().string() + ": " + e.what());
        }
    }
    _saver = std::thread([this] { saveLoop(); });
}

Slaves::~Slaves() {
    stop(false);
    {
        std::lock_guard lock(_mutex);
        _savingEnds = true;
    }
    _wake.notify_all();
    _saver.join();
    save();
}

void Slaves::start() {
    _stopping = false;
    BindAddresses bind = BindAddresses::resolveRole(_config, "master.slave.ip",
                                                    BindAddresses::resolve(_config, "master.ip"));
    int64_t port = parseLong(_config.require("master.bindport"));
    _listeners->start(bind, int(port), "slaves", [this](Fd fd, const Address &from) {
        if (_welcoming >= MAX_HANDSHAKES) {
            logWarn("Refused the connection from " + from.text() + ": too many slaves connect at the same time");
            return;
        }
        ++_welcoming;
        auto shared = std::make_shared<Fd>(std::move(fd));
        spawn([this, shared, from] {
            welcome(std::move(*shared), from);
            --_welcoming;
        });
    });
}

void Slaves::stop(bool shutdownSlaves) {
    _stopping = true;
    _listeners->stop();
    for (const SlavePtr &slave : all()) {
        if (auto c = slave->connection()) {
            if (shutdownSlaves) {
                try {
                    c->sendCommand("shutdown", "shutdown", {});
                } catch (const SlaveUnavailable &) {
                }
            }
            c->end("The master stops");
        }
    }
    std::unique_lock lock(_mutex);
    _wake.wait(lock, [&] { return _threads == 0; });
}

void Slaves::spawn(std::function<void()> f) {
    std::lock_guard lock(_mutex);
    _threads++;
    std::thread([this, f = std::move(f)]() mutable {
        f();
        f = nullptr; // with what it holds
        std::lock_guard lock(_mutex);
        _threads--;
        _wake.notify_all();
    }).detach();
}

void Slaves::welcome(Fd fd, const Address &from) {
    std::shared_ptr<SlaveConnection> connection;
    SlavePtr slave;
    try {
        std::vector<SlavePtr> slaves = all();
        std::optional<std::string> hostName;
        if (std::none_of(slaves.begin(), slaves.end(), [&](const SlavePtr &s) {
                std::vector<HostMask> masks = s->masks();
                return std::any_of(masks.begin(), masks.end(),
                                   [&](const HostMask &mask) { return mask.matchesHost(from, hostName); });
            })) {
            logError("Refused the connection from " + from.text() + ": no slave has a mask for this address");
            return;
        }
        connection = std::make_shared<SlaveConnection>(*this, _tls, std::move(fd), from);
        std::string name = connection->readName();
        std::string reason = refuse(*connection, name, slave);
        if (!reason.empty()) {
            logError("Refused the connection from " + from.text() + (slave ? " for slave " + name : "") + ": " + reason);
            connection->refuse();
            return;
        }
        connection->introduce(slave, _protocols);
        {
            std::lock_guard lock(slave->_mutex);
            if (slave->_connection || slave->_removed || _stopping) {
                logError("Refused the connection from " + from.text() + ": slave " + name + " is already online");
                return;
            }
            slave->_connection = connection;
        }
        logInfo("Slave " + name + " connected from " + from.text());
        connection->start();
    } catch (const std::exception &e) {
        logError("The connection from " + from.text() + (slave ? " of slave " + slave->name() : "") + " failed: "
                + e.what());
    }
}

/** The reason to refuse the connection, or empty. */
std::string Slaves::refuse(SlaveConnection &connection, const std::string &name, SlavePtr &slave) {
    if (!isValidName(name)) {
        return "invalid slave name";
    }
    slave = find(name);
    if (!slave) {
        return "slave " + name + " does not exist, use SITE ADDSLAVE";
    }
    if (slave->isOnline()) {
        return "the slave is already online";
    }
    std::optional<std::string> hostName, ident;
    std::vector<HostMask> masks = slave->masks();
    if (std::none_of(masks.begin(), masks.end(), [&](const HostMask &mask) {
            if (!mask.matchesHost(connection.from(), hostName)) {
                return false;
            }
            if (mask.needsIdent() && !ident) {
                ident = askIdent(connection.fd(), _identTimeout);
            }
            return mask.matchesIdent(ident.value_or(""));
        })) {
        return "the slave has no mask for this address, use SITE SLAVE " + name + " ADDMASK";
    }
    std::string pinned = slave->property(FINGERPRINT), actual = connection.fingerprint();
    if (!trim(pinned).empty()) {
        if (actual.empty()) {
            return "the slave has a pinned certificate, but sent none. Check slavemanager.ssl.client_authentication "
                   "in master.conf";
        }
        if (canonicalFingerprint(pinned) != canonicalFingerprint(actual)) {
            return "its certificate has the fingerprint " + actual + ", expected " + pinned;
        }
    } else if (!actual.empty()) {
        logInfo("Slave " + name + " connected with certificate fingerprint " + actual + ". To only accept this "
                "certificate, run: SITE SLAVE " + name + " SET " + FINGERPRINT + " " + actual);
    }
    if (connection.sharesKey()) {
        logWarn("Slave " + name + " uses the same TLS key as the master (a copy of the master's keystore): anyone with "
                "this slave's files can pose as the master. See UPGRADING.txt");
    }
    return "";
}

bool Slaves::isValidName(const std::string &name) {
    return !name.empty() && name.size() <= 128 && name[0] != '.' && std::all_of(name.begin(), name.end(), [](char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '_'
                || c == '-';
    });
}

SlavePtr Slaves::find(const std::string &name) const {
    std::lock_guard lock(_mutex);
    auto it = _slaves.find(name);
    return it == _slaves.end() ? nullptr : it->second;
}

std::vector<SlavePtr> Slaves::all() const {
    std::lock_guard lock(_mutex);
    std::vector<SlavePtr> slaves;
    for (const auto &[name, slave] : _slaves) {
        slaves.push_back(slave);
    }
    return slaves;
}

std::vector<SlavePtr> Slaves::available() const {
    std::vector<SlavePtr> slaves = all();
    std::erase_if(slaves, [](const SlavePtr &s) { return !s->isAvailable(); });
    return slaves;
}

std::vector<SlavePtr> Slaves::available(const std::vector<std::string> &names) const {
    std::vector<SlavePtr> slaves;
    for (const std::string &name : names) {
        if (SlavePtr slave = find(name); slave && slave->isAvailable()) {
            slaves.push_back(slave);
        }
    }
    return slaves;
}

SlaveStatus Slaves::status() const {
    SlaveStatus sum;
    for (const SlavePtr &slave : available()) {
        if (auto status = slave->status()) {
            sum.add(*status);
        }
    }
    return sum;
}

void Slaves::create(const std::string &name) {
    if (!isValidName(name)) {
        throw std::invalid_argument("Invalid slave name, use letters, digits, '.', '_' and '-' (not starting with '.'), "
                                    "at most 128 characters");
    }
    auto slave = std::make_shared<Slave>(*this, name);
    slave->_dirty = true;
    {
        std::lock_guard lock(_mutex);
        if (!_slaves.emplace(name, slave).second) {
            throw std::invalid_argument("Slave " + name + " exists already");
        }
    }
    slave->save();
}

void Slaves::remove(const std::string &name) {
    SlavePtr slave = find(name);
    if (!slave) {
        throw std::invalid_argument("Slave " + name + " does not exist");
    }
    {
        std::lock_guard saving(slave->_saveMutex);
        std::lock_guard lock(slave->_mutex);
        slave->_removed = true;
        fs::remove(fileOf(name));
    }
    slave->setOffline("Slave has been deleted");
    {
        std::lock_guard lock(_mutex);
        _slaves.erase(name);
    }
    _vfs.removeSlaveEverywhere(name);
}

void Slaves::changeFiles(const std::string &from, const std::string &to, const std::vector<SlavePtr> &slaves) {
    std::vector<std::function<void()>> waiting; // all slaves work at the same time
    for (const SlavePtr &slave : slaves) {
        waiting.push_back(slave->renameOrDelete(from, to));
    }
    for (const auto &wait : waiting) {
        wait();
    }
}

void Slaves::deleteFile(const std::string &path, const std::vector<std::string> &names) {
    renameFile(path, "", names);
}

void Slaves::deleteDirectory(const std::string &path) {
    changeFiles(path, "", all());
}

void Slaves::renameFile(const std::string &from, const std::string &to, const std::vector<std::string> &names) {
    std::vector<SlavePtr> slaves;
    for (const std::string &name : names) {
        if (SlavePtr slave = find(name)) {
            slaves.push_back(slave);
        }
    }
    changeFiles(from, to, slaves);
}

void Slaves::renameDirectory(const std::string &from, const std::string &to) {
    changeFiles(from, to, all());
}

void Slaves::newHour(const tm &local, bool weekStartsOnMonday) {
    if (local.tm_hour != 0) {
        return;
    }
    for (const SlavePtr &slave : all()) {
        std::lock_guard lock(slave->_mutex);
        for (TransferCounts *counts : {&slave->_received, &slave->_sent}) {
            counts->reset(TransferCounts::Day);
            if (local.tm_wday == (weekStartsOnMonday ? 1 : 0)) {
                counts->reset(TransferCounts::Week);
            }
            if (local.tm_mday == 1) {
                counts->reset(TransferCounts::Month);
            }
        }
        slave->changed();
    }
}

void Slaves::announce(SlaveEvent::Type type, const std::string &slave, const std::string &text) {
    if (_listener) {
        _listener({type, slave, text});
    }
}

void Slaves::save() {
    for (const SlavePtr &slave : all()) {
        slave->save();
    }
}

void Slaves::saveLoop() {
    std::unique_lock lock(_mutex);
    while (!_wake.wait_for(lock, std::chrono::seconds(1), [&] { return _savingEnds; })) {
        lock.unlock();
        save();
        lock.lock();
    }
}

} // namespace drftpd
