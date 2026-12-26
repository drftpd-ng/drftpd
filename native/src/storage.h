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
#include "util.h"

#include <atomic>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace drftpd {

/** Checks a path that the master sent: no ".." and no NUL. Throws SlaveError. */
void checkPath(const std::string &path);

/** One slave.root.N. */
class Root {
public:
    explicit Root(const std::string &path); // creates the directory when it is missing

    const std::string &path() const { return _path; }
    std::string file(const std::string &path) const { return _path + "/" + path; }
    DiskStatus space() const;
    int64_t lastUsed() const { return _lastUsed; }
    void touch(); // a file is about to be stored here

private:
    std::string _path;
    std::atomic<int64_t> _lastUsed;
};
using RootPtr = std::shared_ptr<Root>;

/** Chooses the root of a new file: the filters of diskselection.conf. */
class DiskSelection {
public:
    DiskSelection(const Properties &p, std::vector<RootPtr> roots);
    ~DiskSelection();
    RootPtr bestRoot(const std::string &directory) const; // null when every root was removed

    struct Filter;

private:
    std::vector<RootPtr> _roots;
    std::vector<std::unique_ptr<Filter>> _filters;
};

/** Case-insensitive listing of one directory over all roots, for the remerge. */
struct DirectoryContent {
    struct Entry {
        bool directory;
        int64_t lastModified;
        int64_t length;
    };
    int64_t lastModified = 0;
    std::map<std::string, Entry, IgnoreCaseLess> entries;
};
using DirectoryTree = std::map<std::string, DirectoryContent>;

/** The files of the slave. */
class Storage {
public:
    explicit Storage(const Properties &slaveConf);

    const std::vector<RootPtr> &roots() const { return _roots; }
    DiskStatus diskStatus() const;

    std::string find(const std::string &path) const; // the file on disk; throws FileNotFound
    /** The real path of a regular file, which has to be below its root also when links are followed. */
    std::string findRegular(const std::string &path) const;
    bool exists(const std::string &path) const;
    /** Creates a file for writing, and its directory, on the root that the disk selection gives. */
    int create(const std::string &path, std::string &physicalPath);
    void remove(const std::string &path); // a file, or a directory with all in it
    void rename(const std::string &from, const std::string &toDirectory, const std::string &toName);
    uint32_t checksum(const std::string &path) const;

    /**
     * Adds the directories below basePath of every root to the tree, by their master path ("" for the root itself).
     * What cannot be read is reported and left out.
     */
    void walk(const std::string &basePath, DirectoryTree &tree, const std::function<bool()> &cancelled,
              const std::function<void(const std::string &)> &report) const;
    /** "" for "/", otherwise "/a/b". */
    static std::string treeKey(const std::string &masterPath);

private:
    std::vector<RootPtr> _roots;
    std::unique_ptr<DiskSelection> _selection;
    std::mutex _selectionMutex;
};

} // namespace drftpd
