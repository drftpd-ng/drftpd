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
#include "files.h"

#include "master.h"

namespace drftpd {

bool isLegalName(const std::string &name) {
    return !name.empty() && name.find_first_of("/\\*") == std::string::npos && name != "." && name != "..";
}

bool Files::isHidden(const User &user, const std::string &path, bool isDirectory) const {
    return _master.permissions()->isHidden(&user, _master.accounts, path, isDirectory);
}

Entry Files::get(const User &user, const std::string &path) const {
    Entry entry = _master.vfs.get(path);
    if (isHidden(user, entry.path, entry.isDirectory())) {
        throw VfsError(VfsError::NotFound, path + " does not exist");
    }
    return entry;
}

Entry Files::follow(const User &user, const std::string &path) const {
    Entry entry = _master.vfs.follow(path);
    if (isHidden(user, entry.path, entry.isDirectory())) {
        throw VfsError(VfsError::NotFound, path + " does not exist");
    }
    return entry;
}

std::vector<Entry> Files::list(const User &user, const std::string &path) const {
    std::vector<Entry> entries = _master.vfs.list(path);
    auto permissions = _master.permissions();
    std::erase_if(entries, [&](const Entry &e) {
        return permissions->isHidden(&user, _master.accounts, e.path, e.isDirectory());
    });
    return entries;
}

std::string Files::place(const std::string &directory, const std::string &name) const {
    std::string path = resolvePath(directory, name);
    if (path == "/") {
        return path;
    }
    try {
        return joinPath(_master.vfs.follow(parentOf(path)).path, nameOf(path));
    } catch (const VfsError &) {
        return path;
    }
}

namespace {

void check(const Decision &decision, const std::string &message) {
    if (!decision) {
        throw AccessDenied(message, decision.reason);
    }
}

} // namespace

void Files::makeDirectory(const User &user, const std::string &path) const {
    if (isHidden(user, path, true)) {
        throw VfsError(VfsError::NotFound, path + " does not exist");
    }
    check(_master.permissions()->check("makedir", user, _master.accounts, path, true),
          "You are not allowed to create a directory at " + parentOf(path));
    _master.vfs.createDirectory(path, user.name, user.group);
}

void Files::checkUpload(const User &user, const std::string &path) const {
    if (isHidden(user, path, false)) {
        throw VfsError(VfsError::NotFound, path + " does not exist");
    }
    check(_master.permissions()->check("upload", user, _master.accounts, path, false),
          "You are not allowed to upload to " + parentOf(path));
}

void Files::makeLink(const User &user, const std::string &path, const std::string &target) const {
    if (isHidden(user, path, false)) {
        throw VfsError(VfsError::NotFound, path + " does not exist");
    }
    if (get(user, resolvePath(parentOf(path), target)).isLink()) {
        throw AccessDenied("Impossible to point a link to a link");
    }
    _master.vfs.createLink(path, target, user.name, user.group);
}

void Files::checkDelete(const User &user, const Entry &entry) const {
    if (isHidden(user, entry.path, entry.isDirectory())) {
        throw VfsError(VfsError::NotFound, entry.path + " does not exist");
    }
    check(_master.permissions()->check(user.name == entry.user ? "deleteown" : "delete", user, _master.accounts,
                                       entry.path, entry.isDirectory()),
          "You are not allowed to delete " + entry.path);
}

void Files::checkWipe(const User &user, const Entry &entry) const {
    auto permissions = _master.permissions();
    walk(entry, [&](const Entry &e) {
        check(permissions->check("wipe", user, _master.accounts, e.path, e.isDirectory()), e.path == entry.path
              ? "Wiping this path is not allowed" : "Wiping this directory is not allowed: a path inside it is protected");
    });
}

void Files::walk(const Entry &entry, const std::function<void(const Entry &)> &visit) const {
    std::vector<Entry> pending{entry};
    while (!pending.empty()) {
        Entry next = std::move(pending.back());
        pending.pop_back();
        visit(next);
        if (next.isDirectory()) {
            try {
                std::vector<Entry> children = _master.vfs.list(next.path);
                pending.insert(pending.end(), children.begin(), children.end());
            } catch (const VfsError &) {
                // it was deleted meanwhile
            }
        }
    }
}

void Files::remove(const Entry &entry) const {
    struct Removing { // until this is over, nobody can make a new file with the name
        const Files &files;
        const std::string &path;
        Removing(const Files &f, const std::string &p) : files(f), path(p) {
            std::lock_guard lock(files._mutex);
            if (!files._removing.insert(path).second) {
                throw VfsError(VfsError::NotFound, path + " does not exist");
            }
        }
        ~Removing() {
            std::lock_guard lock(files._mutex);
            files._removing.erase(path);
        }
    } removing(*this, entry.path);
    std::optional<Entry> now = _master.vfs.find(entry.path);
    if (!now || now->type != entry.type || now->created != entry.created) { // somebody else was faster
        throw VfsError(VfsError::NotFound, entry.path + " does not exist");
    }
    if (entry.isFile()) {
        _master.slaves.deleteFile(entry.path, entry.slaves);
    } else if (entry.isDirectory()) {
        _master.slaves.deleteDirectory(entry.path);
    }
    _master.vfs.remove(entry.path);
}

void Files::rename(const User &user, const Entry &from, const std::string &to) const {
    if (isHidden(user, from.path, from.isDirectory()) || isHidden(user, to, from.isDirectory())) {
        throw VfsError(VfsError::NotFound, from.path + " does not exist");
    }
    check(_master.permissions()->check(user.name == from.user ? "renameown" : "rename", user, _master.accounts,
                                       from.path, from.isDirectory()),
          "You are not allowed to rename " + from.path);
    moveOrMerge(from, to);
}

void Files::moveOrMerge(const Entry &from, const std::string &to) const {
    std::optional<Entry> existing = _master.vfs.find(to);
    if (from.isDirectory() && existing && existing->isDirectory() && existing->path != from.path) {
        if ((existing->path + "/").rfind(from.path + "/", 0) == 0) {
            throw VfsError(VfsError::Invalid, "A directory can not be moved below itself");
        }
        merge(from, *existing);
        return;
    }
    move(from, to);
}

void Files::removeCopy(const std::string &path, const std::string &slave) const {
    try {
        if (_master.vfs.removeCopy(path, slave)) {
            _master.slaves.deleteFile(path, {slave});
        }
    } catch (const VfsError &) { // the file is gone
    }
}

void Files::move(const Entry &from, const std::string &to) const {
    _master.vfs.rename(from.path, to);
    if (from.isFile()) {
        std::optional<Entry> now = _master.vfs.find(to); // a copy may have been added
        _master.slaves.renameFile(from.path, to, now ? now->slaves : from.slaves);
    } else if (from.isDirectory()) {
        _master.slaves.renameDirectory(from.path, to);
    }
}

/** The larger one of two files with the same name stays. */
void Files::merge(const Entry &from, const Entry &to) const {
    for (const Entry &entry : _master.vfs.list(from.path)) {
        std::string path = joinPath(to.path, entry.name);
        std::optional<Entry> existing = _master.vfs.find(path);
        if (existing && existing->isDirectory() && entry.isDirectory()) {
            merge(entry, *existing);
        } else if (!existing) {
            move(entry, path);
        } else if (existing->isFile() && entry.isFile() && existing->size < entry.size) {
            remove(*existing);
            move(entry, path);
        } else {
            remove(entry);
        }
    }
    remove(from);
}

} // namespace drftpd
