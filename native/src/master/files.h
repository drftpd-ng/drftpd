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
#include "vfs.h"

#include <functional>
#include <mutex>
#include <set>

/** The files of the site as users may see and change them: perms.conf decides, and the slaves follow. */
namespace drftpd {

class Master;

struct AccessDenied : std::runtime_error {
    AccessDenied(const std::string &message, std::string reason = "")
        : std::runtime_error(message), reason(std::move(reason)) {}
    std::string reason; // for the user, often empty
};

/** No "/", "\\" or "*", and not "." or "..". */
bool isLegalName(const std::string &name);

/** A path that is hidden from the user is reported as one that does not exist: VfsError::NotFound. */
class Files {
public:
    explicit Files(Master &master) : _master(master) {}

    Entry get(const User &user, const std::string &path) const;
    /** Follows a link. */
    Entry follow(const User &user, const std::string &path) const;
    std::vector<Entry> list(const User &user, const std::string &path) const;
    bool isHidden(const User &user, const std::string &path, bool isDirectory) const;
    /** The path for something new: with the real path of the directory that it is in, if there is one. */
    std::string place(const std::string &directory, const std::string &name) const;

    // These throw AccessDenied when perms.conf does not allow it.
    void makeDirectory(const User &user, const std::string &path) const;
    void checkUpload(const User &user, const std::string &path) const;
    void makeLink(const User &user, const std::string &path, const std::string &target) const;
    void checkDelete(const User &user, const Entry &entry) const;
    /** To the full new path. A directory is merged into one that exists there. */
    void rename(const User &user, const Entry &from, const std::string &to) const;
    void checkWipe(const User &user, const Entry &entry) const; // and all that is in it

    // Without a look at the permissions.
    /** Not a newer one that has its name now: then this throws VfsError::NotFound. */
    void remove(const Entry &entry) const;
    void move(const Entry &from, const std::string &to) const;
    /** Deletes the copy of the slave, unless it is the last one. */
    void removeCopy(const std::string &path, const std::string &slave) const;
    /** A directory is merged into one that is there already. */
    void moveOrMerge(const Entry &from, const std::string &to) const;
    /** The entry, and all that is below it. */
    void walk(const Entry &entry, const std::function<void(const Entry &)> &visit) const;

private:
    void merge(const Entry &from, const Entry &to) const;

    Master &_master;
    mutable std::mutex _mutex;
    mutable std::set<std::string> _removing; // paths
};

} // namespace drftpd
