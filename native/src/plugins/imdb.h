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
#include "moviesearch.h"

namespace drftpd {

/**
 * Keeps what IMDB knows about a movie with the directory of a release. The movie is the one of the link in the .nfo,
 * or else the one that a search for the name of the release finds. config/plugins/imdb.conf
 */
class Imdb : public plugin::Plugin {
public:
    /** find: for more options of SITE FIND, may be null. */
    Imdb(Master &master, Find *find);

    void load(Host &host) override;
    void reload() override;
    void unload() override { _queue.stop(); }

private:
    struct Settings : LookupSettings {
        explicit Settings(const Properties &config);

        std::string baseUrl;
        std::unique_ptr<OmdbDetails> details;    // null without a key: the pages of baseUrl
        std::unique_ptr<MovieSearch> nameSearch; // null when names of releases are not searched
        std::unique_ptr<MovieSearch> ownTitleSearch;

        MovieSearch *titleSearch() const { return nameSearch ? nameSearch.get() : ownTitleSearch.get(); }
        std::string urlOf(const std::string &id) const { return baseUrl + "/title/" + id; }
    };
    using SettingsPtr = std::shared_ptr<const Settings>;

    /** What is kept with a directory. */
    struct Info : Movie {
        std::string nfoName, url, source;
        int64_t nfoChecksum = 0;
        std::optional<int> score;
        bool isFound = false;

        bool isFromSearch() const { return source == "search"; }
    };
    static Json toJson(const Info &info);
    static Info infoFrom(const Json &json);
    std::optional<Info> known(const std::string &directory) const;
    void keep(const std::string &directory, const std::optional<Info> &info);

    void announce(const std::string &directory, const Info &info) const;
    static Values valuesOf(const Movie &movie, const std::string &url, const char *noNumber, const char *noYear);
    std::string describe(const Entry &directory) const;

    /** Looks for the movie of a release and keeps it. */
    void lookUp(const std::string &directory);
    /** What is known about it now, with the .nfo as it is now; the movie itself may still be missing. */
    std::optional<Info> current(const std::string &directory);
    std::optional<Info> fromNfo(const std::string &directory);
    /** Asks for the movie of info.url. False when the site was asked too often. */
    bool complete(const Settings &settings, Info &info);
    std::optional<Movie> movieAt(const Settings &settings, const std::string &url, bool &isBusy);
    bool canBeSearched(const Settings &settings, const std::string &directory) const;

    Reply show(Call &call);
    Reply create(Call &call);
    Reply remove(Call &call);
    std::vector<Entry> nfosBelow(Call &call, const std::string &directory) const;
    std::string releasesOf(Call &call, const Settings &settings, const Movie &movie, const std::string &key);

    void addOptions(Find &find);
    SettingsPtr settings() const;

    Releases _releases;
    Master &_master;
    mutable std::mutex _mutex;
    SettingsPtr _settings;
    std::atomic<bool> _isBlockLogged{false};
    LookupQueue _queue;
};

} // namespace drftpd
