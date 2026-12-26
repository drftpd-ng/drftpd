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
#include "storage.h"

#include "crc32.h"
#include "net.h"

#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <dirent.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <unistd.h>

namespace drftpd {

static SlaveError ioError(const std::string &what, int error) {
    return SlaveError(error == ENOENT ? ErrorKind::FileNotFound : ErrorKind::IO, what + ": " + errnoText(error));
}

void checkPath(const std::string &path) {
    if (path.find('\0') != std::string::npos) {
        throw SlaveError(ErrorKind::IO, "Invalid path");
    }
    for (const std::string &part : split(path, '/')) {
        if (part == "..") {
            throw SlaveError(ErrorKind::IO, "Invalid path: " + path);
        }
    }
}

static int64_t millisOf(const struct stat &s) {
#ifdef __APPLE__
    const timespec &t = s.st_mtimespec;
#else
    const timespec &t = s.st_mtim;
#endif
    return int64_t(t.tv_sec) * 1000 + t.tv_nsec / 1000000;
}

static bool statOf(const std::string &path, struct stat &s) { // links are not followed
    return lstat(path.c_str(), &s) == 0;
}

/** mkdir -p. Another transfer may create the same directory at the same time. */
static void makeDirectories(const std::string &path) {
    struct stat s;
    if (stat(path.c_str(), &s) == 0 && S_ISDIR(s.st_mode)) {
        return;
    }
    if (mkdir(path.c_str(), 0777) == 0) {
        return;
    }
    int error = errno;
    if (error == ENOENT) {
        size_t slash = path.find_last_of('/', path.find_last_not_of('/'));
        if (slash != std::string::npos && slash > 0) {
            makeDirectories(path.substr(0, slash));
            if (mkdir(path.c_str(), 0777) == 0) {
                return;
            }
            error = errno;
        }
    }
    if (error == EEXIST && stat(path.c_str(), &s) == 0 && S_ISDIR(s.st_mode)) {
        return;
    }
    throw SlaveError(ErrorKind::PermissionDenied, "mkdirs failed on " + path + ": " + errnoText(error));
}

// ---- Root ----

Root::Root(const std::string &path) {
    makeDirectories(path);
    char *real = realpath(path.c_str(), nullptr);
    if (!real) {
        throw std::runtime_error("Invalid root " + path + ": " + errnoText(errno));
    }
    _path = real;
    free(real);
    struct stat s;
    _lastUsed = statOf(_path, s) ? millisOf(s) : 0;
}

DiskStatus Root::space() const {
    struct statvfs s;
    if (statvfs(_path.c_str(), &s) != 0) {
        return {};
    }
    return {int64_t(s.f_bavail) * int64_t(s.f_frsize), int64_t(s.f_blocks) * int64_t(s.f_frsize)};
}

void Root::touch() {
    _lastUsed = nowMillis();
    utimensat(AT_FDCWD, _path.c_str(), nullptr, 0);
}

// ---- Storage ----

Storage::Storage(const Properties &p) {
    for (const std::string &path : p.list("slave.root")) {
        logInfo("slave.root." + std::to_string(_roots.size() + 1) + ": " + path);
        _roots.push_back(std::make_shared<Root>(path));
    }
    for (const RootPtr &a : _roots) {
        for (const RootPtr &b : _roots) {
            if (a != b && (b->path() + "/").rfind(a->path() + "/", 0) == 0) {
                throw std::runtime_error("Overlapping roots: " + a->path() + " and " + b->path());
            }
        }
    }
    std::string selection = p.get("diskselection", "org.drftpd.slave.diskselection.filter.DiskSelectionFilter");
    if (selection != "org.drftpd.slave.diskselection.filter.DiskSelectionFilter") {
        throw std::runtime_error("diskselection=" + selection + " in slave.conf: this slave only has the "
                "DiskSelectionFilter, Java classes can't be loaded");
    }
    _selection = std::make_unique<DiskSelection>(Properties::loadConfig("diskselection.conf"), _roots);
}

DiskStatus Storage::diskStatus() const {
    DiskStatus sum;
    for (const RootPtr &root : _roots) {
        DiskStatus s = root->space();
        sum.free += s.free;
        sum.total += s.total;
    }
    return sum;
}

std::string Storage::find(const std::string &path) const {
    checkPath(path);
    for (const RootPtr &root : _roots) {
        std::string file = root->file(path);
        if (access(file.c_str(), F_OK) == 0) {
            return file;
        }
    }
    throw SlaveError(ErrorKind::FileNotFound, path + " wasn't found in any root");
}

static std::string realPath(const std::string &path) { // empty when there is none
    const std::unique_ptr<char, decltype(&free)> real(realpath(path.c_str(), nullptr), &free);
    return real ? real.get() : "";
}

std::string Storage::findRegular(const std::string &path) const {
    const SlaveError refused(ErrorKind::FileNotFound, "Refused path: " + path);
    if (path.size() < 2 || path[0] != '/' || path.find_first_of(std::string("\\\0", 2)) != std::string::npos) {
        throw refused;
    }
    for (const std::string &part : split(path.substr(1), '/')) {
        if (part.empty() || part == "." || part == "..") {
            throw refused;
        }
    }
    for (const RootPtr &root : _roots) {
        const std::string base = realPath(root->path()), file = realPath(root->file(path));
        if (base.empty() || file.empty()) {
            continue;
        }
        if (file.rfind(base == "/" ? base : base + "/", 0) != 0) {
            throw refused;
        }
        struct stat s;
        if (stat(file.c_str(), &s) == 0 && S_ISREG(s.st_mode)) {
            return file;
        }
    }
    throw SlaveError(ErrorKind::FileNotFound, path + " wasn't found in any root");
}

bool Storage::exists(const std::string &path) const {
    checkPath(path);
    return std::any_of(_roots.begin(), _roots.end(),
            [&](const RootPtr &r) { return access(r->file(path).c_str(), F_OK) == 0; });
}

int Storage::create(const std::string &path, std::string &physicalPath) {
    if (exists(path)) {
        throw SlaveError(ErrorKind::FileExists, "File " + path + " exists");
    }
    size_t slash = path.rfind('/');
    std::string directory = slash == std::string::npos ? "" : path.substr(0, slash);
    std::string name = path.substr(slash + 1);
    RootPtr root;
    {
        std::lock_guard lock(_selectionMutex); // uploads that start together must see each other's choice
        root = _selection->bestRoot(directory);
        if (root) {
            root->touch();
        }
    }
    if (!root) {
        throw SlaveError(ErrorKind::IO, "No suitable root was found.");
    }
    std::string parent = root->file(directory);
    makeDirectories(parent);
    physicalPath = parent + "/" + name;
    int fd = open(physicalPath.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0666);
    if (fd < 0) {
        if (errno == EEXIST) {
            throw SlaveError(ErrorKind::FileExists, "File " + path + " exists");
        }
        throw ioError("Unable to create " + path, errno);
    }
    return fd;
}

/** Lists a directory; false when it cannot be read. */
static bool listDirectory(const std::string &path, std::vector<std::string> &names) {
    DIR *dir = opendir(path.c_str());
    if (!dir) {
        return false;
    }
    errno = 0;
    while (dirent *e = readdir(dir)) {
        std::string name = e->d_name;
        if (name != "." && name != "..") {
            names.push_back(std::move(name));
        }
    }
    int error = errno;
    closedir(dir);
    errno = error;
    return error == 0;
}

static bool removeTree(const std::string &path) {
    struct stat s;
    if (!statOf(path, s)) {
        return errno == ENOENT;
    }
    if (S_ISDIR(s.st_mode)) {
        std::vector<std::string> names;
        listDirectory(path, names);
        for (const std::string &name : names) {
            removeTree(path + "/" + name);
        }
        return rmdir(path.c_str()) == 0 || errno == ENOENT;
    }
    return unlink(path.c_str()) == 0 || errno == ENOENT;
}

void Storage::remove(const std::string &path) {
    checkPath(path);
    if (treeKey(path).empty()) {
        throw SlaveError(ErrorKind::PermissionDenied, "delete failed on " + path);
    }
    for (const RootPtr &root : _roots) {
        std::string file = root->file(path);
        struct stat s;
        if (!statOf(file, s)) {
            continue;
        }
        if (!removeTree(file)) {
            logError("Delete of " + file + " failed: " + errnoText(errno));
            throw SlaveError(ErrorKind::PermissionDenied, "delete failed on " + path);
        }
        logInfo((S_ISDIR(s.st_mode) ? "DELETEDIR: " : "DELETE: ") + path);
    }
}

// ---- rename ----

/** Moves a file to another file system: a root can hold mount points. */
static bool copyAndRemove(const std::string &from, const std::string &to, const struct stat &s) {
    std::string part = to + ".drftpd-moving";
    Fd in(open(from.c_str(), O_RDONLY | O_CLOEXEC));
    Fd out(open(part.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, s.st_mode & 0777));
    if (!in || !out) {
        return false;
    }
    std::vector<char> buffer(1 << 18);
    ssize_t n;
    bool ok = true;
    while (ok && (n = read(in.get(), buffer.data(), buffer.size())) > 0) {
        for (ssize_t done = 0; ok && done < n;) {
            ssize_t w = write(out.get(), buffer.data() + done, size_t(n - done));
            ok = w > 0;
            done += w;
        }
    }
    ok = ok && n == 0;
    timespec times[2];
#ifdef __APPLE__
    times[0] = times[1] = s.st_mtimespec;
#else
    times[0] = times[1] = s.st_mtim;
#endif
    ok = ok && futimens(out.get(), times) == 0 && fsync(out.get()) == 0 && ::rename(part.c_str(), to.c_str()) == 0;
    if (!ok) {
        int error = errno;
        unlink(part.c_str());
        errno = error;
        return false;
    }
    return unlink(from.c_str()) == 0;
}

static void move(const std::string &from, const std::string &to) {
    if (::rename(from.c_str(), to.c_str()) == 0) {
        return;
    }
    struct stat s;
    if (errno == EXDEV && statOf(from, s) && S_ISREG(s.st_mode) && copyAndRemove(from, to, s)) {
        return;
    }
    throw SlaveError(ErrorKind::PermissionDenied, "renameTo(" + from + ", " + to + ") failed: " + errnoText(errno));
}

static std::string conflictName(const std::string &path) {
    std::string base = path + ".drftpd-conflict-" + std::to_string(nowMillis()), name = base;
    struct stat s;
    for (int i = 1; statOf(name, s); i++) {
        name = base + "-" + std::to_string(i);
    }
    return name;
}

/**
 * Moves from to to. When to exists it is a leftover that the master does not know: two directories are merged, a file
 * is replaced by the source, and an entry of the other type is moved aside. The source always ends up at the
 * destination. Links are entries of their own, never followed. Returns how many entries were moved aside.
 */
static int mergeInto(const std::string &from, const std::string &to) {
    struct stat f, t;
    if (!statOf(from, f)) {
        logWarn("rename(), source [" + from + "] no longer exists, skipping");
        return 0;
    }
    if (!statOf(to, t)) {
        move(from, to);
        return 0;
    }
    bool fromDir = S_ISDIR(f.st_mode), toDir = S_ISDIR(t.st_mode);
    if (f.st_dev == t.st_dev && f.st_ino == t.st_ino && fromDir) {
        return 0;
    }
    if (fromDir && toDir) {
        std::vector<std::string> names;
        if (!listDirectory(from, names)) {
            throw SlaveError(ErrorKind::PermissionDenied, "Unable to list directory " + from);
        }
        int aside = 0;
        for (const std::string &name : names) {
            aside += mergeInto(from + "/" + name, to + "/" + name);
        }
        if (rmdir(from.c_str()) != 0 && errno != ENOENT) {
            // something was added to the old path meanwhile (an upload for example), leave it
            logWarn("rename(), [" + from + "] was not removed after merging into [" + to + "]: " + errnoText(errno));
        }
        return aside;
    }
    if (fromDir == toDir) {
        logWarn("rename(), replacing existing file [" + to + "] (" + std::to_string(t.st_size) + " bytes) with ["
                + from + "] (" + std::to_string(f.st_size) + " bytes)");
        move(from, to);
        return 0;
    }
    std::string aside = conflictName(to);
    logWarn("rename(), [" + to + "] is in the way of [" + from + "], moving it aside to [" + aside + "]");
    move(to, aside);
    move(from, to);
    return 1;
}

void Storage::rename(const std::string &from, const std::string &toDirectory, const std::string &toName) {
    checkPath(from);
    checkPath(toDirectory);
    checkPath(toName);
    std::string source = treeKey(from), target = treeKey(toDirectory + "/" + toName);
    if (source.empty() || toName.empty() || toName.find('/') != std::string::npos) {
        throw SlaveError(ErrorKind::PermissionDenied, "Invalid rename of " + from);
    }
    if (target == source) {
        return;
    }
    if (target.rfind(source + "/", 0) == 0) {
        throw SlaveError(ErrorKind::PermissionDenied, "Invalid rename of " + from + " to " + target);
    }
    struct stat s;
    auto has = [&](const RootPtr &root, const std::string &path) { return statOf(root->file(path), s); };
    // Nothing to do without the source: the master repeats a rename when the reply was lost
    if (std::none_of(_roots.begin(), _roots.end(), [&](const RootPtr &r) { return has(r, source); })) {
        return;
    }
    // A target on a root that has no part of the source is a leftover, and would end up next to the renamed entry
    for (const RootPtr &root : _roots) {
        if (!has(root, source) && has(root, target)) {
            std::string file = root->file(target), aside = conflictName(file);
            logWarn("rename(), untracked [" + file + "] is also a destination of [" + from
                    + "], moving it aside to [" + aside + "]");
            move(file, aside);
        }
    }
    for (const RootPtr &root : _roots) {
        if (!has(root, source)) {
            continue;
        }
        makeDirectories(root->file(toDirectory));
        int aside = mergeInto(root->file(source), root->file(target));
        if (aside > 0) {
            logWarn("rename(), [" + from + "] -> [" + target + "] moved " + std::to_string(aside)
                    + " untracked entries aside (*.drftpd-conflict-*), nothing was deleted");
        }
    }
}

uint32_t Storage::checksum(const std::string &path) const {
    Fd in(open(find(path).c_str(), O_RDONLY | O_CLOEXEC));
    if (!in) {
        throw ioError("Unable to open " + path, errno);
    }
#ifdef POSIX_FADV_SEQUENTIAL
    posix_fadvise(in.get(), 0, 0, POSIX_FADV_SEQUENTIAL);
#endif
    std::vector<char> buffer(1 << 18);
    uint32_t crc = 0;
    ssize_t n;
    while ((n = read(in.get(), buffer.data(), buffer.size())) != 0) {
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            throw ioError("Unable to read " + path, errno);
        }
        crc = crc32(crc, buffer.data(), size_t(n));
    }
    return crc;
}

// ---- remerge ----

std::string Storage::treeKey(const std::string &path) {
    std::string key;
    for (const std::string &part : split(path, '/')) {
        if (!part.empty() && part != ".") {
            key += "/" + part;
        }
    }
    return key;
}

namespace {
struct Walker {
    DirectoryTree &tree;
    const std::function<bool()> &cancelled;
    const std::function<void(const std::string &)> &report;

    void problem(const std::string &text) const {
        logWarn(text);
        report(text);
    }

    /** A directory of several roots has the newest time of them. */
    DirectoryContent &open(const std::string &key, int64_t lastModified) const {
        DirectoryContent &content = tree[key];
        content.lastModified = std::max(content.lastModified, lastModified);
        return content;
    }

    void walk(const std::string &path, const std::string &key, int64_t lastModified) const {
        std::vector<std::pair<std::string, std::string>> directories; // on disk, and the name it is listed under
        std::map<std::string, int64_t> times;
        {
            DirectoryContent &content = open(key, lastModified);
            DIR *dir = opendir(path.c_str());
            if (!dir) {
                problem("Error listing directory " + path + " check permissions"); // listed empty
                return;
            }
            for (;;) {
                errno = 0;
                dirent *e = readdir(dir);
                if (!e) {
                    if (errno) {
                        problem("Error listing directory " + path + " check permissions");
                    }
                    break;
                }
                if (cancelled()) {
                    break;
                }
                std::string name = e->d_name;
                if (name == "." || name == "..") {
                    continue;
                }
                struct stat s;
                if (fstatat(dirfd(dir), e->d_name, &s, AT_SYMLINK_NOFOLLOW) != 0) {
                    problem("Error getting file " + path + "/" + name + " check permissions");
                    continue;
                }
                std::string file = path + "/" + name;
                if (S_ISLNK(s.st_mode)) {
                    problem("You have a symbolic link " + file + " -- these are ignored by drftpd");
                    continue;
                }
                if (name.find('\\') != std::string::npos || !isValidUtf8(name)) {
                    problem("The name of " + file + " has a character that drftpd can't use, it is ignored");
                    continue;
                }
                bool directory = S_ISDIR(s.st_mode);
                DirectoryContent::Entry entry{directory, millisOf(s), int64_t(s.st_size)};
                auto [existing, added] = content.entries.try_emplace(name, entry);
                if (!added) {
                    if (existing->first != name && !(directory && existing->second.directory
                            && sameFile(path + "/" + existing->first, s))) {
                        problem("Names that differ only by case: " + file + " is ignored, " + existing->first
                                + " is used");
                        continue;
                    }
                    if (!directory || !existing->second.directory) {
                        problem("File found in multiple roots: " + file + ", using the copy of an earlier root");
                        continue;
                    }
                    if (entry.lastModified > existing->second.lastModified) {
                        existing->second = entry;
                    }
                }
                if (directory) {
                    directories.emplace_back(name, existing->first);
                    times[name] = entry.lastModified;
                }
            }
            closedir(dir);
        }
        for (const auto &[name, listed] : directories) {
            if (cancelled()) {
                return;
            }
            walk(path + "/" + name, key + "/" + listed, times[name]);
        }
    }

    static bool sameFile(const std::string &path, const struct stat &s) {
        struct stat other;
        return statOf(path, other) && other.st_dev == s.st_dev && other.st_ino == s.st_ino;
    }
};
} // namespace

void Storage::walk(const std::string &basePath, DirectoryTree &tree, const std::function<bool()> &cancelled,
                   const std::function<void(const std::string &)> &report) const {
    checkPath(basePath);
    std::string key = treeKey(basePath);
    for (const RootPtr &root : _roots) {
        std::string start = root->path() + key;
        struct stat s;
        if (statOf(start, s) && S_ISDIR(s.st_mode)) {
            Walker{tree, cancelled, report}.walk(start, key, millisOf(s));
        }
    }
}

} // namespace drftpd
