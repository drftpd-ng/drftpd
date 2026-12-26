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

#include "metadata.h"
#include "util.h"

#include <atomic>
#include <condition_variable>
#include <deque>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <thread>

namespace drftpd {

struct VfsError : std::runtime_error {
    enum Kind { NotFound, Exists, Invalid };
    VfsError(Kind kind, const std::string &message) : std::runtime_error(message), kind(kind) {}
    Kind kind;
};

/** A file, directory or link as it was when it was asked for. */
struct Entry {
    enum Type { File, Directory, Link } type = File;
    std::string path, name, user, group;
    int64_t size = 0, lastModified = 0, created = 0;
    std::vector<std::string> slaves; // File
    int64_t checksum = 0, transferTime = 0;
    bool uploading = false, downloading = false;
    std::string target; // Link

    bool isFile() const { return type == File; }
    bool isDirectory() const { return type == Directory; }
    bool isLink() const { return type == Link; }
};

/** A transfer of a file, which ends when the file is deleted. */
class ActiveTransfer {
public:
    virtual ~ActiveTransfer() = default;
    virtual void abort(const std::string &reason) = 0;
    virtual bool isUpload() const = 0;
    virtual std::string slaveName() const = 0;
};

/** What happened in the file system. */
struct VfsEvent {
    enum Type { Created, Deleted, Renamed, Changed } type;
    Entry entry;
    std::string oldPath; // Renamed
};

/**
 * The virtual file system: the tree of the site, without the content of the files. It is kept in memory, directories
 * are read when they are first needed, and changes are written to userdata/vfs in the background, one file for each
 * file, directory and link. Paths are absolute, and names are compared without regard to case.
 */
class Vfs {
public:
    struct Node;
    struct Dir;
    /** Follows one file also when it is renamed or moved. */
    using Ref = std::shared_ptr<Node>;

    Vfs(std::string root, int64_t commitDelayMillis);
    ~Vfs();
    Vfs(const Vfs &) = delete;

    void whenChanged(std::function<void(const VfsEvent &)> f) { _listener = std::move(f); }

    Entry get(const std::string &path); // throws VfsError
    std::optional<Entry> find(const std::string &path);
    /** The content of a directory, sorted by name. */
    std::vector<Entry> list(const std::string &path);
    /** All files and directories with this name, in the same case. Until readAll() is done, some may be missing. */
    std::vector<Entry> named(const std::string &name);
    /** Reads all directories that are not in memory yet, a part at a time, until stopReading(). */
    void readAll();
    void stopReading() { _stopReading = true; }
    /** How many files, directories and links are in memory, and whether that is all of them. */
    std::pair<size_t, bool> entryCount();
    /** Follows a link; the target of a link that leads nowhere is not found. */
    Entry follow(const std::string &path);

    void createDirectory(const std::string &path, const std::string &user, const std::string &group);
    /** With those above it, unless they exist; the new ones belong to "drftpd". */
    void createDirectories(const std::string &path);
    void createFile(const std::string &path, const std::string &user, const std::string &group,
                    const std::string &slave, int64_t size = 0);
    /** An empty file that counts as being uploaded, although the transfer starts later. */
    Ref createUpload(const std::string &path, const std::string &user, const std::string &group,
                     const std::string &slave);
    void createLink(const std::string &path, const std::string &target, const std::string &user,
                    const std::string &group);
    void remove(const std::string &path);
    /** To the full new path, which may not exist yet, except to change the case of the name. */
    void rename(const std::string &from, const std::string &to);

    void setOwner(const std::string &path, const std::string &user, const std::string &group); // empty: unchanged
    void setLastModified(const std::string &path, int64_t time);
    void setCreated(const std::string &path, int64_t time);
    void setSize(const std::string &path, int64_t size);
    void setChecksum(const std::string &path, int64_t checksum);
    void addSlave(const std::string &path, const std::string &slave);
    /** The slave has a copy that was made while the file had this path. False when it was moved or deleted. */
    bool addCopy(const Ref &file, const std::string &path, const std::string &slave);
    /** False when the slave does not have the file, or is the last one that has it. */
    bool removeCopy(const std::string &path, const std::string &slave);
    /** The file is deleted with its last slave. */
    void removeSlave(const std::string &path, const std::string &slave);
    /** Takes the slave from all files, for SITE DELSLAVE. */
    void removeSlaveEverywhere(const std::string &slave);
    int slaveFileCount(const std::string &path, const std::string &slave);

    /** What plugins keep with a file or directory. */
    std::optional<Json> metadata(const std::string &path, const std::string &owner, const std::string &key);
    void setMetadata(const std::string &path, const std::string &owner, const std::string &key,
                     std::optional<Json> value);
    /** The same for the counters that the master itself keeps. */
    void countDownload(const std::string &path, int64_t millis);

    Ref fileAt(const std::string &path);
    /** The transfer belongs to the file until transferEnded(). */
    void transferStarted(const Ref &file, const std::shared_ptr<ActiveTransfer> &transfer);
    void transferEnded(const Ref &file, const std::shared_ptr<ActiveTransfer> &transfer);
    /** Of all files in the directory, and below it. */
    void abortTransfers(const std::string &directory, const std::string &reason);
    /** Where the file is now; empty when it was deleted. */
    std::string pathOf(const Ref &file);
    /** The same file, wherever it is now; nothing when it was deleted, even if a new one has its name. */
    std::optional<Entry> find(const Ref &file);
    /** The end of a complete upload. */
    void uploadCompleted(const Ref &file, int64_t size, int64_t checksum, int64_t transferTime);

    // ---- the listings that a slave sends when it connects ----
    struct RemoteFile {
        std::string name;
        bool directory;
        int64_t size, lastModified;
    };
    struct RemergeResult {
        /** Files whose name is taken by something else on the site. */
        std::vector<std::string> collisions;
        /** Files without a checksum, when asked for. */
        std::vector<std::string> withoutChecksum;
    };
    int64_t remergeStarted(const std::string &slave); // the time
    void remergeEnded(const std::string &slave);
    /** Makes a directory of the site agree with that of the slave. */
    RemergeResult remerge(const std::string &path, std::vector<RemoteFile> files, int64_t lastModified,
                          const std::string &slave, int64_t startedAt, bool wantChecksums);
    void addCollision(const std::string &path, const RemoteFile &file, const std::string &slave);

    /** Computes sizes and slave counts again; the number of directories that were wrong. */
    int repair(const std::string &path);

    /** Writes all changes to the disk. */
    void flush();

private:
    using Lock = std::unique_lock<std::mutex>;
    /** All nodes below the root by name. The nodes of one bucket form a list. */
    class Names {
    public:
        void add(Node &node);
        void remove(Node &node);
        Node *first(const std::string &name) const { return _buckets[indexOf(name)]; }
        size_t size() const { return _size; }

    private:
        size_t indexOf(const std::string &name) const { return std::hash<std::string>()(name) & (_buckets.size() - 1); }
        std::vector<Node *> _buckets = std::vector<Node *>(1024); // a power of two
        size_t _size = 0;
    };
    struct Operation {
        enum Type { Write, Rename, Delete } type;
        std::string path, content; // Rename: content is the new path
    };

    Ref lookup(const std::string &path, int depth = 0);
    std::shared_ptr<Dir> directory(const std::string &path);
    Ref child(Dir &dir, const std::string &name);
    void loadAll(Dir &dir);
    Ref load(Dir &parent, const std::string &name);

    std::shared_ptr<Dir> makeDirectory(Dir &parent, const std::string &name, const std::string &user,
                                       const std::string &group, bool placeholder);
    void makeFile(Dir &parent, const std::string &name, const std::string &user, const std::string &group,
                  const std::string &slave, int64_t size, int64_t lastModified);
    void checkFree(Dir &parent, const std::string &name) const;
    void attach(Dir &parent, const Ref &node, bool updateLastModified);
    void detach(const Ref &node);
    static void collect(const Node &node, std::vector<std::shared_ptr<ActiveTransfer>> &transfers);
    void discard(const Ref &node, std::vector<std::shared_ptr<ActiveTransfer>> &transfers);
    void changeSize(Dir &dir, int64_t change);
    void changeCounts(Dir &dir, const std::map<const std::string *, int> &counts, int sign);
    void touch(Node &node, int64_t lastModified);
    void addSlaveTo(const Ref &file, const std::string *slave);
    void removeSlaveFrom(const Ref &file, const std::string *slave);
    bool keepDuringRemerge(const Node &node, const std::string *slave, int64_t startedAt) const;
    void removeForRemerge(const Ref &node, const std::string *slave, int64_t startedAt);
    void recordMovedAway(Dir &dir, const std::string &name);
    bool movedAwayDuringRemerge(const std::string &path, int64_t startedAt);
    std::shared_ptr<Dir> makeDirectories(const std::string &path);
    void commitSome(Lock &lock, Clock::time_point before);
    int repairNode(Dir &dir);

    void dirty(Node &node);
    void publish(VfsEvent::Type type, const Node &node, const std::string &oldPath = "");
    void enqueue(Operation operation);
    void waitForMoves(); // before something is read from the disk
    void commitLoop();
    void diskLoop();
    void eventLoop();
    void execute(std::deque<Operation> &operations);

    const std::string _root;
    const int64_t _commitDelay;
    std::function<void(const VfsEvent &)> _listener;

    std::mutex _mutex; // the tree
    std::shared_ptr<Dir> _top;
    Names _names;
    bool _hasReadAll = false;
    std::atomic<bool> _stopReading{false};
    std::deque<std::pair<Clock::time_point, Ref>> _dirty;
    std::map<const std::string *, int64_t> _remerges;
    std::vector<std::shared_ptr<Dir>> _withMovedAway;
    std::condition_variable _commitWake;
    bool _stopping = false;

    std::mutex _diskMutex; // the queue of operations; may be taken with _mutex held, not the other way round
    std::condition_variable _diskWake, _diskDone;
    std::deque<Operation> _operations;
    int _pendingMoves = 0;
    bool _diskBusy = false, _diskStopping = false;
    bool _lastTry = false; // at the end: what can not be written now is lost
    uint64_t _temporary = 0;

    std::mutex _eventMutex;
    std::condition_variable _eventWake;
    std::deque<VfsEvent> _events;
    bool _eventStopping = false;

    std::thread _committer, _disk, _eventThread;
};

/** The part before the last slash ("/" for a file in the root), and the part after it. */
std::string parentOf(const std::string &path);
std::string nameOf(const std::string &path);
/** An absolute path without ".", ".." and double slashes; name may be absolute or relative to directory. */
std::string resolvePath(const std::string &directory, const std::string &name);
std::string joinPath(const std::string &directory, const std::string &name);

} // namespace drftpd
