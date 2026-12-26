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
#include "vfs.h"

#include <algorithm>
#include <cerrno>
#include <climits>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <filesystem>
#include <set>
#include <sys/stat.h>
#include <unistd.h>

namespace drftpd {

static const std::string DIR_FILE = ".dirProperties";
static const std::string PACKAGE = "org.drftpd.master.vfs.VirtualFileSystem";
static const std::string FILE_CLASS = PACKAGE + "File";

using Name = const std::string *;

/** The names of users, groups and slaves are kept once: a site has many files, and few of these. */
static Name intern(const std::string &name) {
    static std::mutex mutex;
    static std::set<std::string> names;
    std::lock_guard lock(mutex);
    return &*names.insert(name).first;
}

struct Vfs::Node : std::enable_shared_from_this<Node> {
    /** What few files have. */
    struct Extra {
        Metadata keyed, plugin;
        Json untyped = Json::object("java.util.TreeMap");
        std::vector<Json::Member> unknown;
    };

    explicit Node(Entry::Type type) : type(type) {}
    virtual ~Node() = default;
    Extra &more() {
        if (!extra) {
            extra = std::make_unique<Extra>();
        }
        return *extra;
    }

    const Entry::Type type;
    bool isDirty = false, deleted = false;
    bool placeholder = false; // Dir: the time is not known yet
    std::string name;
    Dir *parent = nullptr; // null for the root and when deleted
    Node *nextInNames = nullptr;
    Name user = nullptr, group = nullptr;
    int64_t size = 0, lastModified = 0, created = 0, movedAt = 0;
    std::unique_ptr<Extra> extra;
};

struct Vfs::Dir : Node {
    Dir() : Node(Entry::Directory) {}
    std::map<std::string, Ref, IgnoreCaseLess> children; // null: not read yet
    std::map<Name, int> counts;                          // files on each slave, with all below
    std::map<std::string, int64_t, IgnoreCaseLess> movedAway;
};

void Vfs::Names::add(Node &node) {
    if (_size == _buckets.size()) {
        std::vector<Node *> old = std::exchange(_buckets, std::vector<Node *>(_size * 2));
        for (Node *n : old) {
            while (n) {
                Node *&bucket = _buckets[indexOf(n->name)];
                Node *next = std::exchange(n->nextInNames, bucket);
                bucket = n;
                n = next;
            }
        }
    }
    Node *&bucket = _buckets[indexOf(node.name)];
    node.nextInNames = bucket;
    bucket = &node;
    _size++;
}

void Vfs::Names::remove(Node &node) {
    Node **place = &_buckets[indexOf(node.name)];
    while (*place != &node) {
        place = &(*place)->nextInNames;
    }
    *place = node.nextInNames;
    _size--;
}

namespace {

struct FileNode : Vfs::Node {
    struct Transient {
        std::vector<std::shared_ptr<ActiveTransfer>> transfers;
        std::map<Name, int64_t> receivedAt;
        bool awaitsUpload = false;
    };
    FileNode() : Node(Entry::File) {}
    std::vector<Name> slaves;
    int64_t checksum = 0, transferTime = 0;
    std::unique_ptr<Transient> now;
};

struct LinkNode : Vfs::Node {
    LinkNode() : Node(Entry::Link) {}
    std::string target;
};

FileNode &asFile(Vfs::Node &node) {
    return static_cast<FileNode &>(node);
}

std::string pathOfNode(const Vfs::Node &node) {
    std::vector<const Vfs::Node *> nodes;
    for (const Vfs::Node *n = &node; n->parent; n = n->parent) {
        nodes.push_back(n);
    }
    std::string path;
    for (size_t i = nodes.size(); i-- > 0;) {
        (path += '/') += nodes[i]->name;
    }
    return path.empty() ? "/" : path;
}

/** The full path that a link leads to. */
std::string targetOf(const Vfs::Node &link) {
    return resolvePath(parentOf(pathOfNode(link)), static_cast<const LinkNode &>(link).target);
}

Entry entryOf(const Vfs::Node &node) {
    Entry e;
    e.type = node.type;
    e.path = pathOfNode(node);
    e.name = node.name;
    e.user = *node.user;
    e.group = *node.group;
    e.size = node.size;
    e.lastModified = node.lastModified;
    e.created = node.created;
    if (node.type == Entry::File) {
        const auto &file = static_cast<const FileNode &>(node);
        for (Name slave : file.slaves) {
            e.slaves.push_back(*slave);
        }
        std::sort(e.slaves.begin(), e.slaves.end());
        e.checksum = file.checksum;
        e.transferTime = file.transferTime;
        e.uploading = file.now && file.now->awaitsUpload;
        for (const auto &transfer : file.now ? file.now->transfers : std::vector<std::shared_ptr<ActiveTransfer>>()) {
            (transfer->isUpload() ? e.uploading : e.downloading) = true;
        }
    } else if (node.type == Entry::Link) {
        e.target = static_cast<const LinkNode &>(node).target;
    }
    return e;
}

std::map<Name, int> countsOf(const Vfs::Node &node) {
    std::map<Name, int> counts;
    if (node.type == Entry::File) {
        for (Name slave : static_cast<const FileNode &>(node).slaves) {
            counts[slave] = 1;
        }
    }
    return counts;
}

// ---- the files on the disk ----

std::string serialize(const Vfs::Node &node, const std::map<Name, int> *counts) {
    static const char *classes[] = {"File", "Directory", "Link"};
    Json json = Json::object(PACKAGE + (node.type == Entry::Directory && !node.parent ? "Root" : classes[node.type]));
    Metadata keyed;
    if (node.type == Entry::File) {
        const auto &file = static_cast<const FileNode &>(node);
        std::vector<Json> slaves;
        for (Name slave : file.slaves) {
            slaves.emplace_back(*slave);
        }
        json.set("_slaves", Json::collection("java.util.HashSet", std::move(slaves)));
        json.set("_size", node.size);
        keyed.set(FILE_CLASS, "checksum", file.checksum);
        keyed.set(FILE_CLASS, "xfertime", file.transferTime);
    } else if (node.type == Entry::Directory) {
        json.set("_size", node.size);
        json.set("_placeHolderLastModified", node.placeholder);
        std::map<std::string, int> sorted;
        for (const auto &[slave, count] : *counts) {
            sorted[*slave] = count;
        }
        Json map = Json::object("java.util.TreeMap");
        for (const auto &[slave, count] : sorted) {
            map.set(slave, int64_t(count));
        }
        json.set("_slaveRefCounts", std::move(map));
    } else {
        json.set("_link", static_cast<const LinkNode &>(node).target);
    }
    json.set("_username", *node.user);
    json.set("_group", *node.group);
    static const Vfs::Node::Extra nothing;
    const auto &extra = node.extra ? *node.extra : nothing;
    for (const auto &item : extra.keyed.items()) {
        keyed.set(item.owner, item.key, item.value);
    }
    json.set("_keyedMap", keyed.toJson());
    json.set("_pluginMap", extra.plugin.toJson());
    json.set("_untypedPluginMap", extra.untyped);
    json.set("_lastModified", node.lastModified);
    json.set("_creationTime", node.created);
    for (const auto &member : extra.unknown) {
        json.set(member.first, member.second);
    }
    return json.print();
}

/** Fills the fields that all have, and takes what is not known here into extra. */
void readCommon(Vfs::Node &node, const Json &json) {
    static const std::set<std::string, std::less<>> known = {"@type", "_slaves", "_size", "_username", "_group",
            "_keyedMap", "_pluginMap", "_untypedPluginMap", "_lastModified", "_creationTime",
            "_placeHolderLastModified", "_slaveRefCounts", "_link"};
    node.user = intern(json.string("_username"));
    node.group = intern(json.string("_group"));
    node.size = json.at("_size").number();
    node.lastModified = json.at("_lastModified").number();
    node.created = json.at("_creationTime").number();
    Metadata keyed = Metadata::fromJson(json.at("_keyedMap")), plugin = Metadata::fromJson(json.at("_pluginMap"));
    if (node.type == Entry::File) {
        auto &file = static_cast<FileNode &>(node);
        auto take = [&](const char *key) { return keyed.remove(FILE_CLASS, key).value_or(Json()).number(); };
        file.checksum = take("checksum");
        file.transferTime = take("xfertime");
    }
    if (!keyed.empty()) {
        node.more().keyed = std::move(keyed);
    }
    if (!plugin.empty()) {
        node.more().plugin = std::move(plugin);
    }
    const Json &untyped = json.at("_untypedPluginMap");
    if (untyped.members().size() > 1) {
        node.more().untyped = untyped;
    }
    for (const auto &member : json.members()) {
        if (!known.count(member.first)) {
            node.more().unknown.push_back(member);
        }
    }
}

void readCounts(std::map<Name, int> &counts, const Json &json) {
    for (const auto &[slave, count] : json.at("_slaveRefCounts").members()) {
        if (slave != "@type" && count.number() > 0) {
            counts[intern(slave)] = int(std::min<int64_t>(count.number(), INT_MAX));
        }
    }
}

bool makeParents(const std::string &path) {
    std::error_code error;
    std::filesystem::create_directories(std::filesystem::path(path).parent_path(), error);
    return !error;
}

void checkName(const std::string &name) {
    if (name.empty() || name == "." || name == ".." || name == DIR_FILE || name.size() > NAME_MAX
            || name.find('/') != std::string::npos || name.find('\0') != std::string::npos
            || name.find_first_of("\r\n") != std::string::npos) {
        throw VfsError(VfsError::Invalid, "This name can not be used");
    }
}

} // namespace

// ---- paths ----

std::string parentOf(const std::string &path) {
    size_t slash = path.rfind('/');
    return slash == 0 || slash == std::string::npos ? "/" : path.substr(0, slash);
}

std::string nameOf(const std::string &path) {
    return path.substr(path.rfind('/') + 1);
}

std::string joinPath(const std::string &directory, const std::string &name) {
    return directory.empty() || directory.back() != '/' ? directory + "/" + name : directory + name;
}

std::string resolvePath(const std::string &directory, const std::string &name) {
    std::vector<std::string> parts;
    for (const std::string &part : split(name.rfind('/', 0) == 0 ? name : directory + "/" + name, '/')) {
        if (part == "..") {
            if (!parts.empty()) {
                parts.pop_back();
            }
        } else if (!part.empty() && part != ".") {
            parts.push_back(part);
        }
    }
    std::string path;
    for (const std::string &part : parts) {
        (path += '/') += part;
    }
    return path.empty() ? "/" : path;
}

// ---- start and end ----

Vfs::Vfs(std::string root, int64_t commitDelayMillis) : _root(std::move(root)), _commitDelay(commitDelayMillis) {
    std::error_code error;
    std::filesystem::create_directories(_root, error);
    if (error) {
        throw std::runtime_error("Unable to create " + _root + ": " + error.message());
    }
    _top = std::make_shared<Dir>();
    _top->name = "/";
    std::string file = _root + "/" + DIR_FILE;
    bool isNew = access(file.c_str(), F_OK) != 0;
    if (isNew) {
        _top->user = _top->group = intern("drftpd");
        _top->lastModified = _top->created = nowMillis();
        _top->placeholder = true;
    } else {
        Json json = Json::parse(readFile(file));
        readCommon(*_top, json);
        _top->placeholder = json.at("_placeHolderLastModified").isTrue();
        readCounts(_top->counts, json);
    }
    std::unique_ptr<DIR, int (*)(DIR *)> dir(opendir(_root.c_str()), closedir);
    while (dirent *e = dir ? readdir(dir.get()) : nullptr) {
        std::string name = e->d_name;
        if (name.rfind(".tmp-", 0) == 0) { // from a master that was killed
            unlink((_root + "/" + name).c_str());
        } else if (name != "." && name != ".." && name != DIR_FILE) {
            _top->children[name];
        }
    }
    if (isNew) {
        dirty(*_top);
    }
    _committer = std::thread([this] { commitLoop(); });
    _disk = std::thread([this] { diskLoop(); });
    _eventThread = std::thread([this] { eventLoop(); });
}

Vfs::~Vfs() {
    {
        std::lock_guard lock(_diskMutex);
        _lastTry = true;
        _diskWake.notify_all();
    }
    flush();
    {
        std::lock_guard lock(_mutex);
        _stopping = true;
        _commitWake.notify_all();
    }
    _committer.join();
    {
        std::lock_guard lock(_diskMutex);
        _diskStopping = true;
        _diskWake.notify_all();
    }
    _disk.join();
    {
        std::lock_guard lock(_eventMutex);
        _eventStopping = true;
        _eventWake.notify_all();
    }
    _eventThread.join();
}

// ---- finding and reading ----

Vfs::Ref Vfs::load(Dir &parent, const std::string &name) {
    waitForMoves();
    std::string path = _root + joinPath(pathOfNode(parent), name);
    struct stat st;
    if (stat(path.c_str(), &st) != 0) {
        logWarn("Entry " + path + " can not be read: " + errnoText(errno));
        return nullptr;
    }
    Ref node;
    try {
        if (S_ISDIR(st.st_mode)) {
            auto dir = std::make_shared<Dir>();
            node = dir;
            std::unique_ptr<DIR, int (*)(DIR *)> names(opendir(path.c_str()), closedir);
            if (!names) {
                throw std::runtime_error("Unable to read " + path + ": " + errnoText(errno));
            }
            while (dirent *e = readdir(names.get())) {
                std::string child = e->d_name;
                if (child != "." && child != ".." && child != DIR_FILE) {
                    dir->children[child];
                }
            }
            try {
                Json json = Json::parse(readFile(path + "/" + DIR_FILE));
                readCommon(*dir, json);
                dir->placeholder = json.at("_placeHolderLastModified").isTrue();
                readCounts(dir->counts, json);
            } catch (const std::runtime_error &e) {
                logWarn("The properties of directory " + path + " are lost, SITE FIXSIZE and SITE FIXSLAVECOUNT "
                        "compute what can be computed again: " + e.what());
                dir->user = dir->group = intern("drftpd");
                dir->lastModified = dir->created = nowMillis();
                dirty(*dir);
            }
        } else {
            Json json = Json::parse(readFile(path));
            if (json.type() == PACKAGE + "Link") {
                auto link = std::make_shared<LinkNode>();
                link->target = json.string("_link");
                node = link;
            } else if (json.type() == FILE_CLASS) {
                auto file = std::make_shared<FileNode>();
                for (const Json &slave : json.at("_slaves").items()) {
                    file->slaves.push_back(intern(slave.text()));
                }
                node = file;
            } else {
                throw std::runtime_error("unknown type " + json.type());
            }
            readCommon(*node, json);
        }
    } catch (const std::runtime_error &e) {
        logError("Entry " + path + " is ignored: " + e.what());
        return nullptr;
    }
    node->name = name;
    node->parent = &parent;
    _names.add(*node);
    return node;
}

Vfs::Ref Vfs::child(Dir &dir, const std::string &name) {
    auto it = dir.children.find(name);
    if (it == dir.children.end()) {
        return nullptr;
    }
    if (!it->second) {
        it->second = load(dir, it->first);
        if (!it->second) {
            dir.children.erase(it);
            return nullptr;
        }
    }
    return it->second;
}

void Vfs::loadAll(Dir &dir) {
    for (auto it = dir.children.begin(); it != dir.children.end();) {
        if (!it->second && !(it->second = load(dir, it->first))) {
            it = dir.children.erase(it);
        } else {
            ++it;
        }
    }
}

Vfs::Ref Vfs::lookup(const std::string &path, int depth) {
    auto missing = [&] { return VfsError(VfsError::NotFound, path + " does not exist"); };
    if (depth > 32) {
        throw missing(); // links that lead to each other
    }
    Ref node = _top;
    std::vector<std::string> parts = split(path, '/');
    for (const std::string &part : parts) {
        if (part.empty() || part == ".") {
            continue;
        }
        if (node->type == Entry::Link) {
            node = lookup(targetOf(*node), depth + 1);
        }
        if (node->type != Entry::Directory) {
            throw missing();
        }
        if (part == "..") {
            node = node->parent ? node->parent->shared_from_this() : node;
            continue;
        }
        node = child(static_cast<Dir &>(*node), part);
        if (!node) {
            throw missing();
        }
    }
    return node;
}

std::shared_ptr<Vfs::Dir> Vfs::directory(const std::string &path) {
    Ref node = lookup(path);
    if (node->type == Entry::Link) {
        node = lookup(targetOf(*node), 1);
    }
    if (node->type != Entry::Directory) {
        throw VfsError(VfsError::Invalid, path + " is not a directory");
    }
    return std::static_pointer_cast<Dir>(node);
}

Entry Vfs::get(const std::string &path) {
    Lock lock(_mutex);
    return entryOf(*lookup(path));
}

std::optional<Entry> Vfs::find(const std::string &path) {
    try {
        return get(path);
    } catch (const VfsError &) {
        return std::nullopt;
    }
}

std::vector<Entry> Vfs::named(const std::string &name) {
    Lock lock(_mutex);
    std::vector<Entry> entries;
    for (const Node *node = _names.first(name); node; node = node->nextInNames) {
        if (node->name == name && node->type != Entry::Link) {
            entries.push_back(entryOf(*node));
        }
    }
    return entries;
}

void Vfs::readAll() {
    std::vector<Ref> pending{_top};
    while (!pending.empty() && !_stopReading) {
        Ref node = std::move(pending.back());
        pending.pop_back();
        Dir &dir = static_cast<Dir &>(*node);
        for (std::string last;;) { // some at a time: others need the lock too
            Lock lock(_mutex);
            auto it = last.empty() ? dir.children.begin() : dir.children.upper_bound(last);
            for (int i = 0; i < 100 && it != dir.children.end(); i++) {
                last = it->first;
                ++it; // child() may remove the one before
                Ref found = node->deleted ? nullptr : child(dir, last);
                if (found && found->type == Entry::Directory) {
                    pending.push_back(found);
                }
            }
            if (it == dir.children.end() || _stopReading) {
                break;
            }
        }
    }
    Lock lock(_mutex);
    _hasReadAll = pending.empty() && !_stopReading;
}

std::pair<size_t, bool> Vfs::entryCount() {
    Lock lock(_mutex);
    return {_names.size(), _hasReadAll};
}

Entry Vfs::follow(const std::string &path) {
    Lock lock(_mutex);
    Ref node = lookup(path);
    for (int i = 0; node->type == Entry::Link; i++) {
        node = lookup(targetOf(*node), i + 1);
    }
    return entryOf(*node);
}

std::vector<Entry> Vfs::list(const std::string &path) {
    Lock lock(_mutex);
    std::shared_ptr<Dir> dir = directory(path);
    loadAll(*dir);
    std::vector<Entry> entries;
    entries.reserve(dir->children.size());
    for (const auto &[name, node] : dir->children) {
        entries.push_back(entryOf(*node));
    }
    return entries;
}

// ---- changing ----

void Vfs::dirty(Node &node) {
    if (!node.isDirty) {
        node.isDirty = true;
        _dirty.emplace_back(Clock::now(), node.shared_from_this());
        if (_dirty.size() == 1) {
            _commitWake.notify_all();
        }
    }
}

void Vfs::touch(Node &node, int64_t lastModified) {
    node.placeholder = false;
    node.lastModified = lastModified;
    dirty(node);
}

void Vfs::changeSize(Dir &dir, int64_t change) {
    for (Dir *d = &dir; change && d; d = d->parent) {
        if (d->size + change < 0) {
            logWarn("The size of " + pathOfNode(*d) + " would become negative, setting it to 0; run SITE FIXSIZE to "
                    "compute it again");
        }
        d->size = std::max<int64_t>(0, d->size + change);
        dirty(*d);
    }
}

void Vfs::changeCounts(Dir &dir, const std::map<Name, int> &counts, int sign) {
    if (counts.empty()) {
        return;
    }
    for (Dir *d = &dir; d; d = d->parent) {
        for (const auto &[slave, count] : counts) {
            int &total = d->counts[slave];
            total += sign * count;
            if (total <= 0) {
                d->counts.erase(slave);
            }
        }
        dirty(*d);
    }
}

void Vfs::attach(Dir &parent, const Ref &node, bool updateLastModified) {
    node->parent = &parent;
    parent.children.erase(node->name); // the key has the case of the name
    parent.children[node->name] = node;
    _names.add(*node);
    parent.movedAway.erase(node->name);
    if (updateLastModified && (parent.lastModified < node->lastModified || parent.placeholder)) {
        touch(parent, node->lastModified);
    }
    parent.created = std::min({parent.created, node->lastModified, node->created});
    dirty(parent);
    dirty(*node);
    changeSize(parent, node->size);
    changeCounts(parent, node->type == Entry::Directory ? static_cast<Dir &>(*node).counts : countsOf(*node), 1);
}

void Vfs::detach(const Ref &node) {
    Dir &parent = *node->parent;
    changeSize(parent, -node->size);
    changeCounts(parent, node->type == Entry::Directory ? static_cast<Dir &>(*node).counts : countsOf(*node), -1);
    parent.children.erase(node->name);
    _names.remove(*node);
    touch(parent, nowMillis());
}

/** After detach(): the node and all below it are gone. Whoever still holds one of them finds it deleted. */
void Vfs::discard(const Ref &node, std::vector<std::shared_ptr<ActiveTransfer>> &transfers) {
    node->deleted = true;
    node->parent = nullptr;
    if (node->type == Entry::File) {
        FileNode &file = asFile(*node);
        if (file.now) {
            transfers.insert(transfers.end(), file.now->transfers.begin(), file.now->transfers.end());
        }
    } else if (node->type == Entry::Directory) {
        for (const auto &child : static_cast<Dir &>(*node).children) {
            if (child.second) {
                _names.remove(*child.second);
                discard(child.second, transfers);
            }
        }
    }
}

void Vfs::checkFree(Dir &parent, const std::string &name) const {
    if (parent.children.count(name)) {
        throw VfsError(VfsError::Exists, joinPath(pathOfNode(parent), name) + " already exists");
    }
}

std::shared_ptr<Vfs::Dir> Vfs::makeDirectory(Dir &parent, const std::string &name, const std::string &user,
                                             const std::string &group, bool placeholder) {
    checkFree(parent, name);
    auto dir = std::make_shared<Dir>();
    dir->name = name;
    dir->user = intern(user);
    dir->group = intern(group);
    dir->lastModified = dir->created = nowMillis();
    dir->placeholder = placeholder;
    attach(parent, dir, !placeholder);
    publish(VfsEvent::Created, *dir);
    return dir;
}

void Vfs::makeFile(Dir &parent, const std::string &name, const std::string &user, const std::string &group,
                   const std::string &slave, int64_t size, int64_t lastModified) {
    checkFree(parent, name);
    auto file = std::make_shared<FileNode>();
    file->name = name;
    file->user = intern(user);
    file->group = intern(group);
    file->slaves.push_back(intern(slave));
    file->size = size;
    file->lastModified = lastModified;
    file->created = std::min(lastModified, nowMillis());
    attach(parent, file, true);
    publish(VfsEvent::Created, *file);
}

void Vfs::createDirectory(const std::string &path, const std::string &user, const std::string &group) {
    checkName(nameOf(path));
    Lock lock(_mutex);
    makeDirectory(*directory(parentOf(path)), nameOf(path), user, group, false);
}

void Vfs::createDirectories(const std::string &path) {
    if (path != "/" && !find(path)) {
        createDirectories(parentOf(path));
        createDirectory(path, "drftpd", "drftpd");
    }
}

void Vfs::createFile(const std::string &path, const std::string &user, const std::string &group,
                     const std::string &slave, int64_t size) {
    checkName(nameOf(path));
    Lock lock(_mutex);
    makeFile(*directory(parentOf(path)), nameOf(path), user, group, slave, size, nowMillis());
}

void Vfs::createLink(const std::string &path, const std::string &target, const std::string &user,
                     const std::string &group) {
    checkName(nameOf(path));
    Lock lock(_mutex);
    std::shared_ptr<Dir> parent = directory(parentOf(path));
    checkFree(*parent, nameOf(path));
    auto link = std::make_shared<LinkNode>();
    link->name = nameOf(path);
    link->target = target;
    link->user = intern(user);
    link->group = intern(group);
    link->lastModified = link->created = nowMillis();
    attach(*parent, link, true);
    publish(VfsEvent::Created, *link);
}

void Vfs::remove(const std::string &path) {
    std::vector<std::shared_ptr<ActiveTransfer>> transfers;
    {
        Lock lock(_mutex);
        Ref node = lookup(path);
        if (!node->parent) {
            throw VfsError(VfsError::Invalid, "The root directory can not be deleted");
        }
        publish(VfsEvent::Deleted, *node);
        recordMovedAway(*node->parent, node->name);
        enqueue({Operation::Delete, pathOfNode(*node), ""});
        detach(node);
        discard(node, transfers);
    }
    for (const auto &transfer : transfers) {
        transfer->abort("File " + path + " is being deleted");
    }
}

void Vfs::rename(const std::string &from, const std::string &to) {
    std::string name = nameOf(to);
    checkName(name);
    Lock lock(_mutex);
    Ref node = lookup(from);
    if (!node->parent) {
        throw VfsError(VfsError::Invalid, "The root directory can not be renamed");
    }
    std::shared_ptr<Dir> parent = directory(parentOf(to));
    auto existing = parent->children.find(name);
    if (existing != parent->children.end() && existing->second != node) {
        throw VfsError(VfsError::Exists, to + " already exists");
    }
    for (Dir *d = parent.get(); d; d = d->parent) {
        if (d == node.get()) {
            throw VfsError(VfsError::Invalid, "A directory can not be moved below itself");
        }
    }
    std::string oldPath = pathOfNode(*node);
    recordMovedAway(*node->parent, node->name);
    detach(node);
    node->name = name;
    node->movedAt = nowMillis();
    attach(*parent, node, true);
    enqueue({Operation::Rename, oldPath, pathOfNode(*node)});
    publish(VfsEvent::Renamed, *node, oldPath);
}

void Vfs::setOwner(const std::string &path, const std::string &user, const std::string &group) {
    Lock lock(_mutex);
    Ref node = lookup(path);
    node->user = user.empty() ? node->user : intern(user);
    node->group = group.empty() ? node->group : intern(group);
    dirty(*node);
    publish(VfsEvent::Changed, *node);
}

void Vfs::setLastModified(const std::string &path, int64_t time) {
    Lock lock(_mutex);
    Ref node = lookup(path);
    touch(*node, time);
    publish(VfsEvent::Changed, *node);
}

void Vfs::setCreated(const std::string &path, int64_t time) {
    Lock lock(_mutex);
    Ref node = lookup(path);
    node->created = time;
    dirty(*node);
    publish(VfsEvent::Changed, *node);
}

static FileNode &requireFile(const Vfs::Ref &node, const std::string &path) {
    if (node->type != Entry::File) {
        throw VfsError(VfsError::Invalid, path + " is not a file");
    }
    return asFile(*node);
}

void Vfs::setSize(const std::string &path, int64_t size) {
    Lock lock(_mutex);
    Ref node = lookup(path);
    requireFile(node, path);
    changeSize(*node->parent, size - node->size);
    node->size = size;
    dirty(*node);
    publish(VfsEvent::Changed, *node);
}

void Vfs::setChecksum(const std::string &path, int64_t checksum) {
    Lock lock(_mutex);
    Ref node = lookup(path);
    requireFile(node, path).checksum = checksum;
    dirty(*node);
}

static bool hasSlave(const FileNode &file, Name slave) {
    return std::find(file.slaves.begin(), file.slaves.end(), slave) != file.slaves.end();
}

void Vfs::addSlave(const std::string &path, const std::string &slave) {
    Lock lock(_mutex);
    Ref node = lookup(path);
    requireFile(node, path);
    addSlaveTo(node, intern(slave));
}

bool Vfs::addCopy(const Ref &node, const std::string &path, const std::string &slave) {
    Lock lock(_mutex);
    if (node->deleted || pathOfNode(*node) != path) {
        return false;
    }
    addSlaveTo(node, intern(slave));
    return true;
}

void Vfs::addSlaveTo(const Ref &node, Name slave) {
    FileNode &file = asFile(*node);
    if (!_remerges.empty()) {
        if (!file.now) {
            file.now = std::make_unique<FileNode::Transient>();
        }
        file.now->receivedAt[slave] = nowMillis();
    }
    if (!hasSlave(file, slave)) {
        file.slaves.push_back(slave);
        changeCounts(*node->parent, {{slave, 1}}, 1);
        dirty(*node);
        publish(VfsEvent::Changed, *node);
    }
}

bool Vfs::removeCopy(const std::string &path, const std::string &slaveName) {
    Name slave = intern(slaveName);
    Lock lock(_mutex);
    Ref node = lookup(path);
    FileNode &file = requireFile(node, path);
    if (!hasSlave(file, slave) || file.slaves.size() < 2) {
        return false;
    }
    removeSlaveFrom(node, slave);
    return true;
}

void Vfs::removeSlaveFrom(const Ref &node, Name slave) {
    FileNode &file = asFile(*node);
    if (!std::erase(file.slaves, slave)) {
        return;
    }
    changeCounts(*node->parent, {{slave, 1}}, -1);
    if (file.slaves.empty()) {
        publish(VfsEvent::Deleted, *node);
        enqueue({Operation::Delete, pathOfNode(*node), ""});
        detach(node);
        std::vector<std::shared_ptr<ActiveTransfer>> transfers;
        discard(node, transfers); // they end by themselves: their slave is gone
    } else {
        dirty(*node);
        publish(VfsEvent::Changed, *node);
    }
}

void Vfs::removeSlave(const std::string &path, const std::string &slave) {
    Lock lock(_mutex);
    Ref node = lookup(path);
    requireFile(node, path);
    removeSlaveFrom(node, intern(slave));
}

void Vfs::removeSlaveEverywhere(const std::string &slave) {
    Lock lock(_mutex);
    loadAll(*_top);
    auto children = _top->children;
    for (const auto &child : children) {
        removeForRemerge(child.second, intern(slave), 0);
    }
}

int Vfs::slaveFileCount(const std::string &path, const std::string &slave) {
    Lock lock(_mutex);
    std::shared_ptr<Dir> dir = directory(path);
    auto it = dir->counts.find(intern(slave));
    return it == dir->counts.end() ? 0 : it->second;
}

std::optional<Json> Vfs::metadata(const std::string &path, const std::string &owner, const std::string &key) {
    Lock lock(_mutex);
    Ref node = lookup(path);
    const Json *value = nullptr;
    if (node->extra && !(value = node->extra->plugin.find(owner, key))) {
        value = node->extra->keyed.find(owner, key);
    }
    return value ? std::optional(*value) : std::nullopt;
}

void Vfs::setMetadata(const std::string &path, const std::string &owner, const std::string &key,
                      std::optional<Json> value) {
    Lock lock(_mutex);
    Ref node = lookup(path);
    if (value) {
        node->more().plugin.set(owner, key, std::move(*value));
    } else if (node->extra) {
        node->extra->plugin.remove(owner, key);
    }
    dirty(*node);
}

void Vfs::countDownload(const std::string &path, int64_t millis) {
    Lock lock(_mutex);
    Ref node = lookup(path);
    Metadata &keyed = node->more().keyed;
    auto old = [&](const char *key) {
        const Json *value = keyed.find(FILE_CLASS, key);
        return value ? value->number() : 0;
    };
    keyed.set(FILE_CLASS, "dltimes", Json::boxed("int", std::to_string(old("dltimes") + 1)));
    keyed.set(FILE_CLASS, "dlduration", old("dlduration") + millis);
    dirty(*node);
}

// ---- transfers ----

Vfs::Ref Vfs::createUpload(const std::string &path, const std::string &user, const std::string &group,
                           const std::string &slave) {
    checkName(nameOf(path));
    Lock lock(_mutex);
    makeFile(*directory(parentOf(path)), nameOf(path), user, group, slave, 0, nowMillis());
    Ref node = lookup(path);
    FileNode &file = asFile(*node);
    file.now = std::make_unique<FileNode::Transient>();
    file.now->awaitsUpload = true;
    return node;
}

Vfs::Ref Vfs::fileAt(const std::string &path) {
    Lock lock(_mutex);
    Ref node = lookup(path);
    requireFile(node, path);
    return node;
}

void Vfs::transferStarted(const Ref &node, const std::shared_ptr<ActiveTransfer> &transfer) {
    Lock lock(_mutex);
    if (node->deleted) {
        throw VfsError(VfsError::NotFound, "The file was deleted before the transfer started");
    }
    FileNode &file = asFile(*node);
    if (!file.now) {
        file.now = std::make_unique<FileNode::Transient>();
    }
    file.now->transfers.push_back(transfer);
    file.now->awaitsUpload = false;
}

void Vfs::transferEnded(const Ref &node, const std::shared_ptr<ActiveTransfer> &transfer) {
    Lock lock(_mutex);
    FileNode &file = asFile(*node);
    if (!file.now) {
        return;
    }
    std::erase(file.now->transfers, transfer);
    if (transfer->isUpload() && !_remerges.empty()) {
        file.now->receivedAt[intern(transfer->slaveName())] = nowMillis();
    }
    if (file.now->transfers.empty() && file.now->receivedAt.empty()) {
        file.now.reset();
    }
}

std::optional<Entry> Vfs::find(const Ref &node) {
    Lock lock(_mutex);
    return !node || node->deleted ? std::nullopt : std::optional(entryOf(*node));
}

void Vfs::collect(const Node &node, std::vector<std::shared_ptr<ActiveTransfer>> &transfers) {
    if (node.type == Entry::File) {
        const auto &file = static_cast<const FileNode &>(node);
        if (file.now) {
            transfers.insert(transfers.end(), file.now->transfers.begin(), file.now->transfers.end());
        }
    } else if (node.type == Entry::Directory) {
        for (const auto &child : static_cast<const Dir &>(node).children) {
            if (child.second) { // one that is not in memory has no transfers
                collect(*child.second, transfers);
            }
        }
    }
}

void Vfs::abortTransfers(const std::string &directory, const std::string &reason) {
    std::vector<std::shared_ptr<ActiveTransfer>> transfers;
    {
        Lock lock(_mutex);
        collect(*lookup(directory), transfers);
    }
    for (const auto &transfer : transfers) {
        transfer->abort(reason);
    }
}

std::string Vfs::pathOf(const Ref &node) {
    Lock lock(_mutex);
    return node->deleted ? "" : pathOfNode(*node);
}

void Vfs::uploadCompleted(const Ref &node, int64_t size, int64_t checksum, int64_t transferTime) {
    Lock lock(_mutex);
    if (node->deleted) {
        return;
    }
    FileNode &file = asFile(*node);
    changeSize(*node->parent, size - node->size);
    file.size = size;
    file.checksum = checksum;
    file.transferTime = transferTime;
    touch(file, nowMillis());
    if (file.parent->lastModified < file.lastModified) {
        touch(*file.parent, file.lastModified);
    }
    publish(VfsEvent::Changed, file);
}

// ---- remerge ----

int64_t Vfs::remergeStarted(const std::string &slave) {
    Lock lock(_mutex);
    return _remerges[intern(slave)] = nowMillis();
}

void Vfs::remergeEnded(const std::string &slave) {
    Lock lock(_mutex);
    _remerges.erase(intern(slave));
    if (_remerges.empty()) {
        for (const auto &dir : _withMovedAway) {
            dir->movedAway.clear();
        }
        _withMovedAway.clear();
    }
}

/** A slave that is sending its listings may still list the name: it must not come back. */
void Vfs::recordMovedAway(Dir &dir, const std::string &name) {
    if (!_remerges.empty()) {
        if (dir.movedAway.empty()) {
            _withMovedAway.push_back(std::static_pointer_cast<Dir>(dir.shared_from_this()));
        }
        dir.movedAway[name] = nowMillis();
    }
}

static bool wasMovedAway(const Vfs::Dir &dir, const std::string &name, int64_t startedAt) {
    auto it = dir.movedAway.find(name);
    return startedAt > 0 && it != dir.movedAway.end() && it->second >= startedAt;
}

bool Vfs::movedAwayDuringRemerge(const std::string &path, int64_t startedAt) {
    for (std::string child = path; child != "/"; child = parentOf(child)) {
        try {
            if (wasMovedAway(*directory(parentOf(child)), nameOf(child), startedAt)) {
                return true;
            }
        } catch (const VfsError &) {
            // look further up
        }
    }
    return false;
}

bool Vfs::keepDuringRemerge(const Node &node, Name slave, int64_t startedAt) const {
    if (startedAt > 0 && (node.created >= startedAt || node.movedAt >= startedAt)) {
        return true;
    }
    if (node.type != Entry::File) {
        return false;
    }
    const auto &file = static_cast<const FileNode &>(node);
    if (!file.now) {
        return false;
    }
    auto received = file.now->receivedAt.find(slave);
    return (startedAt > 0 && received != file.now->receivedAt.end() && received->second >= startedAt)
            || std::any_of(file.now->transfers.begin(), file.now->transfers.end(), [&](const auto &transfer) {
                return transfer->isUpload() && transfer->slaveName() == *slave;
            });
}

void Vfs::removeForRemerge(const Ref &node, Name slave, int64_t startedAt) {
    if (keepDuringRemerge(*node, slave, startedAt) || node->type == Entry::Link) {
        return;
    }
    if (node->type == Entry::File) {
        removeSlaveFrom(node, slave);
        return;
    }
    Dir &dir = static_cast<Dir &>(*node);
    if (!dir.counts.count(slave)) {
        return;
    }
    loadAll(dir);
    auto children = dir.children;
    for (const auto &child : children) {
        removeForRemerge(child.second, slave, startedAt);
    }
    if (dir.children.empty() && !children.empty()) {
        publish(VfsEvent::Deleted, dir);
        enqueue({Operation::Delete, pathOfNode(dir), ""});
        detach(node);
        std::vector<std::shared_ptr<ActiveTransfer>> transfers;
        discard(node, transfers);
    }
}

std::shared_ptr<Vfs::Dir> Vfs::makeDirectories(const std::string &path) {
    try {
        return directory(path);
    } catch (const VfsError &e) {
        if (e.kind != VfsError::NotFound || path == "/") {
            throw;
        }
    }
    checkName(nameOf(path));
    return makeDirectory(*makeDirectories(parentOf(path)), nameOf(path), "drftpd", "drftpd", true);
}

Vfs::RemergeResult Vfs::remerge(const std::string &path, std::vector<RemoteFile> files, int64_t lastModified,
                                const std::string &slaveName, int64_t startedAt, bool wantChecksums) {
    RemergeResult result;
    Name slave = intern(slaveName);
    std::map<std::string, const RemoteFile *, IgnoreCaseLess> listed;
    for (const RemoteFile &file : files) {
        if (!listed.emplace(file.name, &file).second) {
            logWarn("Slave " + slaveName + " has names in " + path + " that differ only in case, " + file.name
                    + " is left out");
        }
    }

    Lock lock(_mutex);
    std::shared_ptr<Dir> dir;
    try {
        dir = directory(path);
    } catch (const VfsError &e) {
        if (e.kind == VfsError::NotFound && movedAwayDuringRemerge(path, startedAt)) {
            return result;
        }
        dir = makeDirectories(path);
    }
    if (dir->lastModified < lastModified || dir->placeholder) {
        touch(*dir, lastModified);
    }
    loadAll(*dir);
    std::vector<Ref> gone;
    for (const auto &[name, node] : dir->children) {
        if (!listed.count(name)) {
            gone.push_back(node);
        }
    }
    for (const Ref &node : gone) {
        removeForRemerge(node, slave, startedAt);
    }
    for (const auto &[name, remote] : listed) {
        try {
            Ref node = child(*dir, name);
            if (!node) {
                if (wasMovedAway(*dir, name, startedAt)) {
                    continue;
                }
                checkName(name);
                if (remote->directory) {
                    makeDirectory(*dir, name, "drftpd", "drftpd", true);
                } else {
                    makeFile(*dir, name, "drftpd", "drftpd", slaveName, remote->size, remote->lastModified);
                    if (wantChecksums && remote->size > 0) {
                        result.withoutChecksum.push_back(joinPath(path, name));
                    }
                }
                continue;
            }
            if (remote->directory) {
                if (node->type == Entry::File) {
                    logWarn("Slave " + slaveName + " has a directory " + joinPath(path, name) + ", which is a file on "
                            "the site");
                }
                continue;
            }
            if (node->type != Entry::File) {
                result.collisions.push_back(name);
                continue;
            }
            FileNode &file = asFile(*node);
            bool known = hasSlave(file, slave);
            if (file.size == remote->size) {
                if (!known) {
                    file.slaves.push_back(slave);
                    changeCounts(*dir, {{slave, 1}}, 1);
                    dirty(file);
                    publish(VfsEvent::Changed, file);
                }
                if (wantChecksums && file.checksum == 0 && file.size > 0) {
                    result.withoutChecksum.push_back(joinPath(path, file.name));
                }
            } else if (known && keepDuringRemerge(file, slave, startedAt)) {
                continue;
            } else if (known && file.slaves.size() == 1) {
                changeSize(*dir, remote->size - file.size);
                file.size = remote->size;
                dirty(file);
                publish(VfsEvent::Changed, file);
            } else {
                if (known) {
                    removeSlaveFrom(node, slave);
                }
                result.collisions.push_back(name);
            }
        } catch (const VfsError &e) {
            logWarn("Slave " + slaveName + ": " + joinPath(path, name) + " is left out: " + e.what());
        }
    }
    return result;
}

void Vfs::addCollision(const std::string &path, const RemoteFile &file, const std::string &slave) {
    Lock lock(_mutex);
    std::shared_ptr<Dir> dir = directory(path);
    if (!dir->children.count(file.name)) {
        makeFile(*dir, file.name, "drftpd", "drftpd", slave, file.size, file.lastModified);
    }
}

// ---- repair ----

int Vfs::repairNode(Dir &dir) {
    int wrong = 0;
    int64_t size = 0;
    std::map<Name, int> counts;
    loadAll(dir);
    for (const auto &[name, node] : dir.children) {
        if (node->type == Entry::Directory) {
            wrong += repairNode(static_cast<Dir &>(*node));
        }
        size += node->size;
        for (const auto &[slave, count] :
                node->type == Entry::Directory ? static_cast<Dir &>(*node).counts : countsOf(*node)) {
            counts[slave] += count;
        }
    }
    if (size != dir.size || counts != dir.counts) {
        wrong++;
        dir.size = size;
        dir.counts = std::move(counts);
        dirty(dir);
    }
    return wrong;
}

int Vfs::repair(const std::string &path) {
    Lock lock(_mutex);
    std::shared_ptr<Dir> dir = directory(path);
    int64_t size = dir->size;
    std::map<Name, int> counts = dir->counts;
    int wrong = repairNode(*dir);
    if (dir->parent) {
        changeSize(*dir->parent, dir->size - size);
        changeCounts(*dir->parent, counts, -1);
        changeCounts(*dir->parent, dir->counts, 1);
    }
    return wrong;
}

// ---- events ----

void Vfs::publish(VfsEvent::Type type, const Node &node, const std::string &oldPath) {
    if (_listener) {
        std::lock_guard lock(_eventMutex);
        _events.push_back({type, entryOf(node), oldPath});
        _eventWake.notify_all();
    }
}

void Vfs::eventLoop() {
    std::unique_lock lock(_eventMutex);
    for (;;) {
        _eventWake.wait(lock, [this] { return !_events.empty() || _eventStopping; });
        if (_events.empty()) {
            return;
        }
        VfsEvent event = std::move(_events.front());
        _events.pop_front();
        lock.unlock();
        try {
            _listener(event);
        } catch (const std::exception &e) {
            logError(std::string("Error while a change of the file system was handled: ") + e.what());
        }
        lock.lock();
    }
}

// ---- writing in the background ----

void Vfs::enqueue(Operation operation) {
    std::lock_guard lock(_diskMutex);
    _pendingMoves += operation.type != Operation::Write;
    _operations.push_back(std::move(operation));
    _diskWake.notify_all();
}

void Vfs::waitForMoves() {
    std::unique_lock lock(_diskMutex);
    _diskDone.wait(lock, [this] { return _pendingMoves == 0; });
}

/** Hands what was changed before that time to the disk thread. The lock is free from time to time. */
void Vfs::commitSome(Lock &lock, Clock::time_point before) {
    int count = 0;
    while (!_dirty.empty() && _dirty.front().first <= before) {
        Ref node = std::move(_dirty.front().second);
        _dirty.pop_front();
        node->isDirty = false;
        if (!node->deleted) {
            bool isDir = node->type == Entry::Directory;
            std::string path = pathOfNode(*node);
            enqueue({Operation::Write, isDir ? joinPath(path, DIR_FILE) : path,
                    serialize(*node, isDir ? &static_cast<Dir &>(*node).counts : nullptr)});
        }
        if (++count % 100 == 0) {
            lock.unlock();
            {
                std::unique_lock disk(_diskMutex);
                _diskDone.wait(disk, [this] { return _operations.size() < 5000; });
            }
            lock.lock();
        }
    }
}

void Vfs::commitLoop() {
    Lock lock(_mutex);
    while (!_stopping) {
        if (_dirty.empty()) {
            _commitWake.wait(lock);
            continue;
        }
        Clock::time_point due = _dirty.front().first + std::chrono::milliseconds(_commitDelay);
        if (due > Clock::now()) {
            _commitWake.wait_until(lock, due, [this] { return _stopping; });
            continue;
        }
        commitSome(lock, Clock::now() - std::chrono::milliseconds(_commitDelay));
    }
}

void Vfs::flush() {
    {
        Lock lock(_mutex);
        commitSome(lock, Clock::now());
    }
    std::unique_lock lock(_diskMutex);
    _diskDone.wait(lock, [this] { return _operations.empty() && !_diskBusy; });
}

void Vfs::diskLoop() {
    std::unique_lock lock(_diskMutex);
    for (;;) {
        _diskWake.wait(lock, [this] { return !_operations.empty() || _diskStopping; });
        if (_operations.empty()) {
            return;
        }
        // Many files are made safe on the disk in one step, which is much faster than one by one
        std::deque<Operation> batch;
        do {
            batch.push_back(std::move(_operations.front()));
            _operations.pop_front();
        } while (batch.front().type == Operation::Write && batch.size() < 500 && !_operations.empty()
                && _operations.front().type == Operation::Write);
        _diskBusy = true;
        lock.unlock();
        execute(batch);
        lock.lock();
        _diskBusy = false;
        _pendingMoves -= batch.front().type != Operation::Write;
        _diskDone.notify_all();
    }
}

void Vfs::execute(std::deque<Operation> &operations) {
    const Operation &first = operations.front();
    std::string path = _root + first.path;
    if (first.type == Operation::Delete) {
        std::error_code error;
        std::filesystem::remove_all(path, error);
        if (error) {
            logError("Unable to delete " + path + ", it comes back after a restart: " + error.message());
        }
        return;
    }
    if (first.type == Operation::Rename) {
        std::string to = _root + first.content;
        makeParents(to);
        // what was not written yet is written to the new place later
        if (::rename(path.c_str(), to.c_str()) != 0 && errno != ENOENT) {
            logError("Unable to rename " + path + " to " + to + ": " + errnoText(errno));
        }
        return;
    }

    for (bool warned = false;; warned = true) {
        std::vector<std::string> temporary;
        std::string failure;
        int last = -1;
        for (const Operation &operation : operations) {
            std::string file = _root + "/.tmp-" + std::to_string(_temporary++);
            temporary.push_back(file);
            int fd = open(file.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
            const std::string &content = operation.content;
            if (fd < 0 || write(fd, content.data(), content.size()) != ssize_t(content.size())) {
                failure = "Unable to write " + operation.path + ": " + errnoText(errno);
            }
#ifndef __linux__
            fsync(fd);
#endif
            if (last >= 0) {
                close(last);
            }
            last = fd;
            if (!failure.empty()) {
                break;
            }
        }
#ifdef __linux__
        if (failure.empty() && (operations.size() == 1 ? fsync(last) : syncfs(last)) != 0) {
            failure = "Unable to write the file system: " + errnoText(errno);
        }
#endif
        if (last >= 0) {
            close(last);
        }
        if (failure.empty()) {
            for (size_t i = 0; i < operations.size(); i++) {
                std::string to = _root + operations[i].path;
                if (::rename(temporary[i].c_str(), to.c_str()) != 0
                        && !(errno == ENOENT && makeParents(to) && ::rename(temporary[i].c_str(), to.c_str()) == 0)) {
                    logError("Unable to write " + to + ": " + errnoText(errno));
                    unlink(temporary[i].c_str());
                }
            }
            return;
        }
        for (const std::string &file : temporary) {
            unlink(file.c_str());
        }
        if (!warned) {
            logError(failure + ". It is tried again every 5 seconds");
        }
        std::unique_lock lock(_diskMutex);
        if (_diskWake.wait_for(lock, std::chrono::seconds(5), [this] { return _lastTry; })) {
            logError(failure);
            return;
        }
    }
}

} // namespace drftpd
