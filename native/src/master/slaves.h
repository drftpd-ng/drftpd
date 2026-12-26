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

#include "accounts.h"
#include "link.h"
#include "vfs.h"

#include <condition_variable>
#include <deque>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <set>
#include <thread>

/** The slaves: what userdata/slaves keeps of them, and the connections of those that are online. */
namespace drftpd {

/** The slave went offline, or was not online to begin with. */
struct SlaveUnavailable : std::runtime_error {
    using std::runtime_error::runtime_error;
};

/** The slave could not do what it was asked to do. */
struct SlaveFailure : std::runtime_error {
    enum Kind { Failed, NotFound, Exists, Unsupported, TimedOut };
    SlaveFailure(Kind kind, const std::string &message) : std::runtime_error(message), kind(kind) {}
    Kind kind;
};

enum class Direction { Unknown, Upload, Download }; // as the client sees it

class SlaveConnection;

/** One data connection of a slave, from the PASV or PORT on. */
class SlaveTransfer : public ActiveTransfer {
public:
    struct Status {
        int64_t checksum = 0, elapsed = 0, transferred = 0;
        bool finished = false, failed = false;
        bool isSlow = false, isDenied = false, isMissing = false, isExisting = false; // why it failed
        std::string error;
        int64_t speed() const { return elapsed > 0 ? transferred * 1000 / elapsed : 0; } // bytes per second
    };

    SlaveTransfer(const std::shared_ptr<SlaveConnection> &slave, std::string slaveName, int index, uint16_t port);

    uint16_t port() const { return _port; } // where the slave listens
    Direction direction() const { return _direction; }
    std::string path() const;
    Status status() const;

    /** Lets the slave wait for the connection, from an address like "*@*". The transfer runs on its own then. */
    void start(Direction direction, const std::string &path, char type, int64_t position, const std::string &from,
               int64_t minSpeed, int64_t maxSpeed);
    /** Becomes readable when the transfer has ended, so that a thread can wait for this and something else. */
    int endedFd() const { return _ended[0].get(); }

    void abort(const std::string &reason) override;
    bool isUpload() const override { return _direction == Direction::Upload; }
    std::string slaveName() const override { return _slaveName; }

private:
    friend class SlaveConnection;
    /** False when it had ended before. */
    bool update(const Status &status);

    const std::weak_ptr<SlaveConnection> _slave;
    const std::string _slaveName;
    const int _index;
    const uint16_t _port;
    std::atomic<Direction> _direction{Direction::Unknown};
    mutable std::mutex _mutex;
    std::string _path;
    Status _status;
    Fd _ended[2];
};

/** "private", "loopback" and so on, or null for a public address. */
const char *nonPublicKind(const Address &address);

struct SlaveStatus {
    int64_t free = 0, total = 0;
    int uploads = 0, downloads = 0;
    int64_t uploadSpeed = 0, downloadSpeed = 0; // bytes per second

    void add(const SlaveStatus &other);
};

struct SlaveEvent {
    enum Type { Online, Offline, Message } type;
    std::string slave, text;
};

class Slaves;
class Listeners;

class Slave : public std::enable_shared_from_this<Slave> {
public:
    using Property = std::pair<std::string, std::string>;

    Slave(Slaves &all, std::string name) : _all(all), _name(std::move(name)) {}

    const std::string &name() const { return _name; }
    bool isOnline() const { return bool(connection()); }
    bool isAvailable() const; // online, and its files are known
    bool isRemerging() const;
    int64_t availableSince() const; // 0 when it is not

    // ---- settings ----
    std::vector<HostMask> masks() const;
    bool addMask(const HostMask &mask); // false when it was there
    bool removeMask(const HostMask &mask);
    std::string property(const std::string &key, const std::string &fallback = "") const;
    std::vector<Property> properties() const;
    void setProperty(const std::string &key, const std::string &value);
    bool removeProperty(const std::string &key);
    bool hasKeyword(const std::string &keyword) const;

    // ---- state ----
    /** Nothing when the slave is offline. */
    std::optional<SlaveStatus> status() const;
    std::vector<std::shared_ptr<SlaveTransfer>> transfers() const;
    TransferCounts received() const; // uploads of clients
    TransferCounts sent() const;
    int64_t lastTransfer(Direction direction) const;
    void setLastTransfer(Direction direction, int64_t time);
    int64_t lastOnline() const;
    size_t remergeQueueSize() const;
    std::string address() const; // that it connected from
    std::string version() const, runtime() const, tlsText() const;
    std::string fingerprint() const; // of its certificate; empty when it is offline or has none
    /** "pasv_addr", or where else the address for passive connections comes from. */
    std::string passiveAddressSource() const;
    /** The address for passive connections of clients that use AF_INET or AF_INET6. */
    std::optional<Address> passiveAddress(int family) const;
    /** The files that wait for a rename or delete. */
    size_t renameQueueSize() const;

    // ---- requests, which throw SlaveUnavailable or SlaveFailure ----
    std::shared_ptr<SlaveTransfer> listen(bool encrypted, bool tlsClient, int family); // 0: any
    std::shared_ptr<SlaveTransfer> connect(const Address &to, uint16_t port, bool encrypted, bool tlsClient);
    bool isTlsReady() const;
    int64_t checksum(const std::string &path);
    java::ValuePtr systemInfo();
    /** For the messages of plugins: the answer of the slave. */
    java::ValuePtr request(const std::string &name, const std::vector<std::string> &args);
    /** Reads the files below the path from the slave again. */
    void remerge(const std::string &path);

    void setOffline(const std::string &reason);
    /** Tells the program to end. */
    void shutdown();

private:
    friend class SlaveConnection;
    friend class Slaves;
    struct Operation {
        std::string from, to; // to is empty for a delete
    };

    std::shared_ptr<SlaveConnection> connection() const;
    std::shared_ptr<SlaveConnection> online() const; // throws SlaveUnavailable
    std::shared_ptr<SlaveConnection> available() const;
    /** Sends it, or keeps it until the slave is back. */
    std::function<void()> renameOrDelete(const std::string &from, const std::string &to);

    void read(const Json &json);
    Json toJson() const; // with _mutex held
    void changed() { _dirty = true; }
    void save(); // when something changed

    Slaves &_all;
    const std::string _name;
    mutable std::mutex _mutex;
    std::mutex _saveMutex; // taken before _mutex
    std::vector<HostMask> _masks;
    std::vector<Property> _properties;
    std::deque<Operation> _queue; // for when the slave is back
    TransferCounts _received, _sent;
    int64_t _lastUpload = 0, _lastDownload = 0;
    bool _dirty = false, _removed = false;
    std::shared_ptr<SlaveConnection> _connection;
};

using SlavePtr = std::shared_ptr<Slave>;

class Slaves {
public:
    /** Reads the slaves of the site. */
    Slaves(const std::string &userdata, Vfs &vfs, const Properties &config);
    ~Slaves();
    Slaves(const Slaves &) = delete;

    /** Where it waits for slaves. */
    const BindAddresses &addresses() const { return _addresses; }

    void whenSomethingHappens(std::function<void(const SlaveEvent &)> f) { _listener = std::move(f); }
    /** What slaves have to understand besides the basic protocol, for plugins. Before start(). */
    void needProtocol(const std::string &name) { _protocols.push_back(name); }
    /** Accepts connections. Throws when it can not listen. */
    void start();
    /** Disconnects all slaves, and tells them to end when asked. */
    void stop(bool shutdownSlaves);

    SlavePtr find(const std::string &name) const; // null when there is none
    std::vector<SlavePtr> all() const;            // sorted by name
    std::vector<SlavePtr> available() const;
    /** Of these names. */
    std::vector<SlavePtr> available(const std::vector<std::string> &names) const;
    SlaveStatus status() const; // the sum of all
    /** Throws std::invalid_argument for a name that is taken or not allowed. */
    void create(const std::string &name);
    void remove(const std::string &name);

    // ---- the files; slaves that are offline do it when they are back ----
    void deleteFile(const std::string &path, const std::vector<std::string> &slaves);
    void deleteDirectory(const std::string &path);
    void renameFile(const std::string &from, const std::string &to, const std::vector<std::string> &slaves);
    void renameDirectory(const std::string &from, const std::string &to);

    void newHour(const tm &local, bool weekStartsOnMonday);
    void save();

private:
    friend class Slave;
    friend class SlaveConnection;
    static bool isValidName(const std::string &name);
    std::string fileOf(const std::string &name) const { return _directory + "/" + name + ".json"; }
    /** Runs it in a thread that stop() waits for. */
    void spawn(std::function<void()> f);
    void welcome(Fd fd, const Address &from);
    std::string refuse(SlaveConnection &connection, const std::string &name, SlavePtr &slave);
    void changeFiles(const std::string &from, const std::string &to, const std::vector<SlavePtr> &slaves);
    void announce(SlaveEvent::Type type, const std::string &slave, const std::string &text);
    void saveLoop();

    const std::string _directory;
    Vfs &_vfs;
    const Properties _config;
    const BindAddresses _addresses;
    std::shared_ptr<TlsContext> _tls;
    std::vector<std::string> _protocols{"BasicProtocol"};
    std::function<void(const SlaveEvent &)> _listener;

    size_t _pauseThreshold, _resumeThreshold;
    int _identTimeout;
    bool _wantChecksums, _deleteCollisions;

    mutable std::mutex _mutex;
    std::map<std::string, SlavePtr> _slaves;
    int _threads = 0;
    bool _savingEnds = false;
    std::condition_variable _wake;
    std::atomic<int> _welcoming{0};
    std::atomic<bool> _stopping{false};
    std::unique_ptr<Listeners> _listeners;
    std::thread _saver;
};

} // namespace drftpd
