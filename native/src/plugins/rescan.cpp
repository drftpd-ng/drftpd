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

#include "zipscriptsettings.h"

#include <algorithm>
#include <deque>

/** SITE RESCAN: checks files that are on the site already. It reports while it goes on, as it can take long. */
namespace drftpd {

namespace {

const std::string BAD_SUFFIX = ".bad";

void print(Call &call, const std::string &line) {
    call.session.printText("200- " + line + "\r\n");
}

std::string checksumsText(int64_t expected, const std::string &actual) {
    return "SFV: " + formatChecksum(expected) + " SLAVE: " + actual;
}

/** False when the user may not do it. */
template<typename Function> bool isPermitted(Function function) {
    try {
        function();
        return true;
    } catch (const AccessDenied &) {
        return false;
    }
}

bool isListable(const std::string &name) {
    return name[0] != '.' && !hasExtension(name, ".sfv") && !hasExtension(name, BAD_SUFFIX.c_str())
            && name == trim(name) && name.find_first_of("\t\r\n\v\f") == std::string::npos;
}

} // namespace

struct Zipscript::RescanOptions {
    bool isRecursive = false, force = true, deletesBad = true, deletesEmpty = true;
    bool isQuiet = false, isQuick = false, marksBad = false, makesSfv = false;
    std::string path;

    explicit RescanOptions(const std::vector<std::string> &words) {
        for (const std::string &word : words) {
            auto is = [&](const char *option) { return equalsIgnoreCase(word, option); };
            if (is("-r")) {
                isRecursive = true;
            } else if (is("noforce")) {
                force = false;
            } else if (is("nodelete")) {
                deletesBad = false;
            } else if (is("nodelete0byte")) {
                deletesEmpty = false;
            } else if (is("quiet")) {
                isQuiet = true;
            } else if (is("quick")) {
                isQuick = true;
            } else if (is("markbad")) {
                marksBad = true;
            } else if (is("makesfv")) {
                makesSfv = true;
            } else {
                path += (path.empty() ? "" : " ") + word;
            }
        }
        // To calculate all checksums again makes no sense when nothing follows from it
        force = force && !isQuick && (deletesBad || deletesEmpty || marksBad);
    }
};

int64_t Zipscript::checksumFor(const RescanOptions &options, const Entry &file) {
    Entry wanted = file;
    if (options.force) {
        wanted.checksum = 0; // so that a slave reads the file
    }
    return releases.checksum(wanted);
}

Reply Zipscript::rescan(Call &call) {
    RescanOptions options(call.words());
    User user = call.account();
    std::string path = options.path.empty() ? call.session.directory()
                                            : resolvePath(call.session.directory(), options.path);
    std::optional<Entry> start;
    try {
        start = _master.files.follow(user, path);
    } catch (const VfsError &) {
        return {500, options.path + " is not a valid file or directory"};
    }
    if (start->isFile()) {
        if (options.isRecursive) {
            return {500, "Not possible to recursively work on a single file"};
        }
        rescanFile(call, user, options, *start);
        return replies::ok();
    }
    std::deque<std::string> directories{start->path};
    while (!directories.empty() && !call.session.shouldStop()) {
        std::string directory = directories.front();
        directories.pop_front();
        try {
            if (options.isRecursive) {
                for (const Entry &entry : _master.files.list(user, directory)) {
                    if (entry.isDirectory()) {
                        directories.push_back(entry.path);
                    }
                }
            }
            rescanDirectory(call, user, options, directory);
        } catch (const VfsError &e) { // it was moved or deleted meanwhile
            print(call, "Error rescanning " + directory + ": " + e.what());
        }
    }
    return replies::ok();
}

void Zipscript::rescanDirectory(Call &call, const User &user, const RescanOptions &options,
                                const std::string &directory) {
    std::optional<Sfv> sfv;
    try {
        sfv = releases.sfv(directory);
    } catch (const SlaveUnavailable &) {
        print(call, "No available slave with sfv for: " + directory);
        return;
    } catch (const SlaveFailure &e) {
        print(call, "Unable to read the sfv of " + directory + ": " + e.what());
        return;
    }
    if (!sfv) {
        if (options.makesSfv) {
            makeSfv(call, user, options, directory);
        }
        rescanZips(call, user, options, directory);
        return;
    }
    print(call, "Rescanning: " + directory);
    for (const auto &[name, expected] : sfv->entries) {
        if (call.session.shouldStop()) {
            return;
        }
        rescanEntry(call, user, options, name, joinPath(directory, name), expected, false);
    }
    rescanZips(call, user, options, directory);
}

void Zipscript::rescanFile(Call &call, const User &user, const RescanOptions &options, const Entry &file) {
    std::string directory = parentOf(file.path);
    std::optional<Sfv> sfv;
    try {
        sfv = releases.sfv(directory);
    } catch (const std::runtime_error &e) {
        print(call, "No available slave with sfv for: " + directory);
    }
    if (!sfv) {
        print(call, "Unable to obtain SFVInfo, cannot do anything");
        return;
    }
    print(call, "Rescanning single file (" + file.name + ") in: " + directory);
    auto entry = sfv->entries.find(file.name);
    if (entry == sfv->entries.end()) {
        print(call, "File (" + file.name + ") does not exist in sfv");
    } else {
        rescanEntry(call, user, options, file.name, file.path, entry->second, true);
        rescanZips(call, user, options, directory);
    }
}

void Zipscript::rescanEntry(Call &call, const User &user, const RescanOptions &options, const std::string &name,
                            const std::string &path, int64_t expected, bool isSingle) {
    std::optional<Entry> file;
    int64_t checksum = 0;
    try {
        file = _master.files.get(user, path);
        if (!file->isFile()) {
            print(call, checksumsText(expected, name) + " INVALID VFS ENTRY");
            return;
        }
        if (file->uploading) { // the checksum of a part tells nothing
            print(call, file->name + "(skipped, still being uploaded)");
            return;
        }
        if (options.isQuick && file->checksum != 0 && file->checksum == expected) {
            if (isSingle) {
                print(call, file->name + "(skipped, known CRC matches SFV)");
            }
            return;
        }
        checksum = checksumFor(options, *file);
    } catch (const VfsError &) {
        print(call, checksumsText(expected, name) + " MISSING");
        return;
    } catch (const SlaveUnavailable &) {
        print(call, checksumsText(expected, name) + " OFFLINE");
        return;
    } catch (const SlaveFailure &e) {
        logWarn("No checksum of " + path + ": " + e.what());
    }

    std::string status;
    auto removeIt = [&] {
        return isPermitted([&] {
            _master.files.checkDelete(user, *file);
            remove(*file);
        });
    };
    if (checksum == expected && (checksum != 0 || file->size == 0)) {
        status = options.isQuiet ? "" : "OK";
    } else if (checksum == 0 && file->size == 0) {
        status = "ZEROBYTE";
        if (options.deletesEmpty) {
            status += removeIt() ? " - deleted" : " - not deleted, permission denied";
        }
    } else if (checksum == 0) {
        status = "FAILED - failed to checksum file";
    } else {
        status = "FAILED - checksum mismatch";
        if (options.marksBad) {
            std::string badName = file->name + BAD_SUFFIX;
            try {
                bool done = isPermitted([&] { _master.files.rename(user, *file, file->path + BAD_SUFFIX); });
                status += done ? " - renamed to " + badName : " - not renamed, permission denied";
            } catch (const VfsError &) {
                status += " - not marked, " + badName + " already exists";
            }
        } else if (options.deletesBad && !removeIt()) {
            status += " - not deleted, permission denied";
        }
    }
    if (!status.empty()) {
        print(call, file->name + "(" + status + ") " + checksumsText(expected, formatChecksum(checksum)));
    }
}

void Zipscript::rescanZips(Call &call, const User &user, const RescanOptions &options, const std::string &directory) {
    bool hasZips = false;
    for (const Entry &file : releases.zipFiles(directory)) {
        if (file.size == 0 || file.uploading || _master.files.isHidden(user, file.path, false)) {
            continue;
        }
        if (call.session.shouldStop()) {
            return;
        }
        hasZips = true;
        try {
            if (releases.isIntactZip(file)) {
                if (!options.isQuiet) {
                    print(call, file.name + " - Zip integrity check OK");
                }
                continue;
            }
            bool isDeleted = isPermitted([&] {
                _master.files.checkDelete(user, file);
                remove(file);
            });
            print(call, file.name + " - Zip integrity check failed, "
                    + (isDeleted ? "deleting file" : "not deleted (permission denied)"));
        } catch (const SlaveUnavailable &) {
            print(call, file.name + " - No available slave found to perform zip integrity check");
        } catch (const SlaveFailure &e) {
            logWarn("The zip file " + file.path + " could not be checked: " + e.what());
            print(call, file.name + " - Slave encountered an error whilst checking zip integrity");
        }
    }
    if (!hasZips) {
        return;
    }
    std::string name = nameOf(directory);
    try {
        std::optional<Diz> diz = releases.refreshDiz(directory);
        if (!options.isQuiet) {
            print(call, diz ? name + " - DIZ info refreshed, expecting " + std::to_string(diz->total) + " files"
                            : name + " - No usable DIZ info found");
        }
    } catch (const std::runtime_error &e) {
        logDebug("No file_id.diz for " + directory + ": " + e.what());
        print(call, name + " - Unable to refresh DIZ info, keeping the previous one");
    }
}

void Zipscript::makeSfv(Call &call, const User &user, const RescanOptions &options, const std::string &directory) {
    if (directory == "/") {
        return;
    }
    std::string name = nameOf(directory) + ".sfv", path = joinPath(directory, name);
    if (!_master.permissions()->check("upload", user, _master.accounts, path, false)) {
        print(call, "Not creating " + name + ", no upload permission in " + directory);
        return;
    }
    std::string content = "; Generated by DrFTPD SITE RESCAN\r\n", slave;
    std::map<std::string, int64_t, IgnoreCaseLess> checksums;
    std::vector<Entry> files = _master.vfs.list(directory);
    if (std::any_of(files.begin(), files.end(), [](const Entry &e) { return hasExtension(e.name, ".sfv"); })) {
        return;
    }
    for (const Entry &file : files) {
        if (!file.isFile()) {
            continue;
        }
        if (call.session.shouldStop()) {
            return;
        }
        if (_master.files.isHidden(user, file.path, false)) {
            print(call, "Not creating " + name + " in " + directory);
            return;
        }
        if (file.uploading || file.size == 0 || !isListable(file.name)) {
            continue;
        }
        try {
            checksums[file.name] = checksumFor(options, file);
        } catch (const std::runtime_error &e) {
            logDebug("No checksum of " + file.path + ": " + e.what());
            print(call, "Not creating " + name + ", " + file.name + " OFFLINE");
            return;
        }
        if (checksums[file.name] == 0) {
            print(call, "Not creating " + name + ", failed to checksum " + file.name);
            return;
        }
        if (slave.empty()) {
            std::vector<SlavePtr> slaves = _master.slaves.available(file.slaves);
            slave = slaves.empty() ? "" : slaves[0]->name();
        }
    }
    if (checksums.empty()) {
        return;
    }
    for (const auto &[file, checksum] : checksums) {
        content += file + " " + formatChecksum(checksum) + "\r\n";
    }
    try {
        if (!releases.createFile(path, content, user.name, user.group, slave)) {
            throw std::runtime_error("it exists already");
        }
        print(call, "Created " + name + " with " + std::to_string(checksums.size()) + " entries in: " + directory);
    } catch (const std::runtime_error &e) {
        logWarn("Unable to create " + path + ": " + e.what());
        print(call, "Unable to create " + name + ": " + e.what());
    }
}

} // namespace drftpd
