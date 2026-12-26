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

#include "drftpd/plugin.h"
#include "master.h"
#include "pattern.h"
#include "releases.h"

namespace drftpd {

/** SITE REQUEST and the like: directories for releases that users wish for. config/plugins/request.conf */
class Requests : public plugin::Plugin {
public:
    explicit Requests(Master &master) : _releases(master), _master(master) {}

    void load(Host &host) override;
    void reload() override;

private:
    struct Settings {
        std::string directory, prefix, filledPrefix;
        DatePattern date;
        int perWeek; // 0: any number
        Permission unlimited;
        bool givesBack; // a deleted request does not count for the week
        std::vector<Pattern> denied;
        int64_t minimum; // bytes to fill a request
        bool creditsUploaders; // or who used SITE REQFILLED
    };
    struct Item {
        std::string name, user, prefix;
        int64_t created = 0; // seconds since 1970
        std::string directory() const { return prefix + user + "-" + name; }
    };
    /** The files of a release that is to fill a request. */
    struct Fill {
        struct SfvDirectory {
            std::string path;
            enum Problem { None, Pending, Unreadable, Incomplete } problem = None;
            int present = 0, total = 0;
        };
        std::vector<Entry> files;
        std::optional<SfvDirectory> problem; // the first one
        std::vector<std::pair<std::string, std::string>> ignored; // directories, and why their .sfv does not count
        bool hasSfv = false, isReadable = true;
        std::set<std::string> verified; // paths of files that match an .sfv
    };
    using Items = std::vector<Item>;

    std::shared_ptr<const Settings> settings() const;
    static int64_t minimumOf(const Properties &config);
    std::string directoryFor(const Call &call) const;
    /** Both throw VfsError when the directory is gone. */
    Items items(const std::string &directory) const;
    void store(const std::string &directory, const Items &items) const;
    static Items::iterator find(Items &items, const std::string &name);

    /** For IRC; credited is empty when nobody is told about credits. */
    void announce(const char *type, const Call &call, const std::string &directory, const Item &item,
                  const std::string &credited = "");
    Reply add(Call &call);
    Reply list(Call &call);
    Reply fill(Call &call);
    Reply remove(Call &call);
    Reply repair(Call &call);
    void userRenamed(const std::string &from, const std::string &to);
    void userDeleted(const std::string &name);

    Fill check(const std::string &directory);
    void checkSfv(const std::string &directory, Fill &fill);
    static std::string whyIgnored(const std::vector<Entry> &files, const std::string &owner, const Sfv *sfv);
    /** Who has uploaded enough of it. */
    std::vector<std::string> uploaders(const Fill &fill, int64_t minimum, int64_t &total) const;
    void count(const std::string &user, const char *key, int change);

    Releases _releases;
    Master &_master;
    std::mutex _changing; // held while requests are read and written
    mutable std::mutex _mutex;
    std::shared_ptr<const Settings> _settings;
};

} // namespace drftpd
