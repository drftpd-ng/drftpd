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

#include "find.h"
#include "lookup.h"
#include "tvshow.h"

namespace drftpd {

/** Keeps what tvmaze.com knows about a show or an episode with the directory of a release. config/plugins/tvmaze.conf */
class TvMaze : public plugin::Plugin {
public:
    /** find: for more options of SITE FIND, may be null. */
    TvMaze(Master &master, Find *find);

    void load(Host &host) override;
    void reload() override;
    void unload() override { _queue.stop(); }

private:
    struct Settings : LookupSettings {
        explicit Settings(const Properties &config);

        std::vector<std::string> allSections() const;

        std::string apiUrl;
        ShowDates dates;
    };
    using SettingsPtr = std::shared_ptr<const Settings>;

    std::optional<Show> known(const std::string &directory) const;
    /** Asks tvmaze.com; throws std::runtime_error with a text for the user. */
    static Show search(const Settings &settings, const std::string &text);
    void check(const std::string &directory);
    void announce(const std::string &directory) const; // the show, when it is known
    void lookUp(const std::string &directory);

    Reply show(Call &call);
    Reply create(Call &call);
    Reply remove(Call &call);
    /** The directories at and below the one of the command that it is for; empty when it is in none of the sections. */
    std::vector<std::string> directoriesOf(Call &call, const std::string &start) const;
    std::string releasesOf(Call &call, const Settings &settings, const Show &show, const std::string &key) const;

    std::string describe(const Entry &directory) const;
    void addOptions(Find &find);
    SettingsPtr settings() const;

    Master &_master;
    mutable std::mutex _mutex;
    SettingsPtr _settings;
    LookupQueue _queue;
};

} // namespace drftpd
