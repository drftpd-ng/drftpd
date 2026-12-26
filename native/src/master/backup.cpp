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
#include "backup.h"

#include "util.h"

#include "text.h"

#include <filesystem>
#include <fstream>
#include <unistd.h>

namespace fs = std::filesystem;

namespace drftpd {

namespace {

const std::string PREFIX = "backup-";

/** The search index of the Java master is large, and this master neither reads nor changes it. */
bool belongsToBackup(const std::string &name) {
    return name != "index" && !name.starts_with("index.") && !name.starts_with(PREFIX);
}

} // namespace

std::string backupBeforeFirstStart(const std::string &userdata) {
    const fs::path data(userdata), note = data / (PREFIX + "6.0.txt"), part = data / (PREFIX + "part");
    try {
        if (fs::exists(note)) {
            return "";
        }
        fs::create_directories(data);
        std::vector<fs::path> entries;
        for (const auto &entry : fs::directory_iterator(data)) {
            if (belongsToBackup(entry.path().filename().string())) {
                entries.push_back(entry.path());
            }
        }
        std::string name;
        if (!entries.empty()) {
            name = PREFIX + "before-6.0-" + formatTime(nowMillis(), "%Y%m%d-%H%M%S");
            logInfo("First start with this data: copying it to " + (data / name).string());
            fs::remove_all(part); // of a start that was interrupted
            fs::create_directory(part);
            fs::permissions(part, fs::perms::owner_all); // there are password hashes in it
            for (const fs::path &entry : entries) {
                fs::copy(entry, part / entry.filename(), fs::copy_options::recursive);
            }
            sync();
            fs::rename(part, data / name);
        }
        std::ofstream out(note);
        out << (name.empty() ? "There was no data before the first start of DrFTPD 6.0.\n"
                             : "The data before the first start of DrFTPD 6.0 is in " + name + ".\n"
                               "Delete that directory when you no longer need it. Without this file the next start makes "
                               "another copy.\n");
        if (!out.flush()) {
            throw std::runtime_error("cannot write " + note.string());
        }
        return name.empty() ? "" : (data / name).string();
    } catch (const std::exception &e) {
        std::error_code ignored;
        fs::remove_all(part, ignored);
        throw std::runtime_error(std::string("The backup before the first start failed: ") + e.what()
                + ". To start without one, create the file " + note.string());
    }
}

} // namespace drftpd
