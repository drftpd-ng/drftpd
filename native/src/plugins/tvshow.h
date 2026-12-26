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

#include "json.h"
#include "text.h"

#include <optional>
#include <string>
#include <vector>

/** Television shows, as tvmaze.com describes them. */
namespace drftpd {

struct Episode {
    int id = 0, season = 0, number = 0, runtime = 0;
    std::string url, name, aired, summary; // aired: 2011-04-18T01:00:00+00:00
};

struct Show {
    int id = 0, runtime = 0;
    std::string url, name, type, language, status, premiered, network, country, summary;
    std::vector<std::string> genres;
    std::optional<Episode> previous, next;
    std::vector<Episode> episodes; // the ones that were asked for
};

/** What to look for; -1 for no season or episode, and empty texts for what was not given. */
struct ShowQuery {
    std::string title, year, country;
    int season = -1, episode = -1;

    /** From "Some Show 2005 US s01e02", also with dots and as 1x02. */
    static ShowQuery parse(const std::string &text);
};

/** The id of the first show in the results of a search that fits; empty when none does. */
std::string bestShow(const Json &results, const ShowQuery &query);
/** Without the previous and the next episode, of which it only has the addresses. */
Show showFrom(const Json &json, const ShowQuery &query);
std::string episodeLink(const Json &show, const char *name); // previousepisode or nextepisode; empty without one
Episode episodeFrom(const Json &json);

/** As it is kept with a directory. */
Json toJson(const Show &show);
Show keptShow(const Json &json);

/** How the dates of a show are printed. */
class ShowDates {
public:
    /** The patterns of 5.0. The time zone is one like -05:00, America/New_York or empty for the one of the site. */
    ShowDates(const std::string &date, const std::string &time, const std::string &zone);

    /** With the values of the episode, when there is just one. */
    Values valuesOf(const Show &show) const;
    Values valuesOf(const Show &show, const Episode &episode) const;
    /** "1y2m3w4d 5h" between two times in seconds. */
    static std::string age(int64_t from, int64_t to);

private:
    void add(Values &values, const std::string &prefix, const Episode &episode) const;
    std::string format(const std::string &aired, bool isTime) const;

    std::string _date, _time, _zone;
};

/** Seconds since 1970 of 2011-04-18T01:00:00+00:00 or 2011-04-18; nothing for anything else. */
std::optional<int64_t> isoTime(const std::string &text);

} // namespace drftpd
