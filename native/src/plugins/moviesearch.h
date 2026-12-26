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
#include "lookup.h"

/** Finds movies by the name of a release or by a title, and tells about them. */
namespace drftpd {

struct Movie {
    std::string title = "N|A", language = "N|A", country = "N|A", director = "N|A", genres = "N|A", plot = "N|A";
    std::optional<int> year, rating, votes, runtime; // rating: 78 is 7.8
};

struct MovieTitle {
    std::string title;
    std::optional<int> year;
};

/** One of the movies that a source found. */
struct FoundMovie {
    enum Type { Movie, TvMovie, Other };
    std::string id, title;
    std::optional<int> year;
    Type type = Movie;
};

/** Gets an address; the second one is the Authorization header. Throws std::runtime_error. */
using Fetcher = std::function<std::string(const std::string &url, const std::string &authorization)>;

bool isImdbId(const std::string &id); // tt0083658
/** The id in the address of a movie; empty when there is none. */
std::string imdbIdIn(const std::string &url);

/** Takes Some.Movie.1982.German.1080p.BluRay.x264-GRP apart. */
class ReleaseNameParser {
public:
    ReleaseNameParser(std::vector<Pattern> tags, std::vector<std::string> filters, int lastYear);
    /** Nothing for television, and when nothing tells where the title ends. */
    std::optional<MovieTitle> parse(const std::string &name) const;

private:
    bool isTag(const std::string &word) const;
    bool isYear(const std::string &word) const;

    std::vector<Pattern> _tags, _filters;
    int _lastYear;
};

/** In lower case, only ASCII letters, digits and single spaces, without "The" at the start. */
std::string normalizedTitle(const std::string &title);

struct Scoring {
    static constexpr int EXACT_TITLE = 60, SIMILAR_TITLE = 40, SAME_YEAR = 40, NEAR_YEAR = 20, MARGIN = 5;

    int minScore = 90;
    bool acceptsWithoutYear = false, allowsTvMovies = false;

    struct Match {
        FoundMovie candidate;
        int score;
    };
    /** Nothing when it can not be that movie. */
    std::optional<int> score(const MovieTitle &wanted, const FoundMovie &candidate) const;
    std::vector<Match> rank(const MovieTitle &wanted, const std::vector<FoundMovie> &candidates) const;
    /** The one that it is, without a doubt. */
    std::optional<Match> select(const MovieTitle &wanted, const std::vector<FoundMovie> &candidates) const;
};

/** A web site that searches movies. */
struct MovieSource {
    std::string name;
    std::function<std::vector<FoundMovie>(const MovieTitle &)> search;
    /** The IMDB id of a candidate; empty when there is none. */
    std::function<std::string(const FoundMovie &)> imdbId = [](const FoundMovie &c) { return c.id; };
};
MovieSource omdbSource(const std::string &key, Fetcher fetch);
MovieSource tmdbSource(const std::string &key, Fetcher fetch);
MovieSource suggestSource(Fetcher fetch);

class MovieSearch {
public:
    struct Outcome {
        enum Status { Found, NotFound, Busy } status = NotFound;
        std::string id = {};
        int score = 0;
    };
    MovieSearch(MovieSource source, Scoring scoring, ReleaseNameParser parser, int64_t hitMillis, int64_t missMillis,
                std::shared_ptr<RateLimit> limit)
            : _source(std::move(source)), _scoring(scoring), _parser(std::move(parser)), _cache(hitMillis, missMillis),
              _limit(std::move(limit)) {}

    bool isMovie(const std::string &release) const { return _parser.parse(release).has_value(); }
    Outcome byRelease(const std::string &name);
    /** What a user typed: a title, maybe with the year at the end. */
    Outcome byTitle(const std::string &text);

private:
    struct Hit {
        std::string id;
        int score;
    };
    Outcome search(const MovieTitle &wanted, bool isTyped);

    const MovieSource _source;
    const Scoring _scoring;
    const ReleaseNameParser _parser;
    ExpiringCache<Hit> _cache;
    const std::shared_ptr<RateLimit> _limit;
};

/** What OMDb knows about a movie. */
class OmdbDetails {
public:
    OmdbDetails(std::string key, Fetcher fetch, int64_t hitMillis, int64_t missMillis, std::shared_ptr<RateLimit> limit)
            : _key(std::move(key)), _fetch(std::move(fetch)), _cache(hitMillis, missMillis), _limit(std::move(limit)) {}

    /** Sets isBusy when it can not be asked now. */
    std::optional<Movie> get(const std::string &id, bool &isBusy);
    static Movie movieFrom(const Json &json);

private:
    const std::string _key;
    const Fetcher _fetch;
    ExpiringCache<Movie> _cache;
    const std::shared_ptr<RateLimit> _limit;
};

/** From <url.base>/title/<id>/reference; nothing when it is not the page of a movie. */
std::optional<Movie> movieFromPage(const std::string &html);

} // namespace drftpd
