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
#include "check.h"

#include <filesystem>

#include "plugins/moviesearch.h"
#include "plugins/plaintext.h"
#include "plugins/speedtests.h"
#include "plugins/tvshow.h"

using namespace drftpd;

namespace {

const std::string OMDB_MATRIX = R"({"Search":[
    {"Title":"The Matrix","Year":"1999","imdbID":"tt0133093","Type":"movie","Poster":"N/A"},
    {"Title":"The Matrix Revisited","Year":"2001","imdbID":"tt0295432","Type":"movie","Poster":"N/A"},
    {"Title":"The Matrix Reloaded","Year":"2003","imdbID":"tt0234215","Type":"movie"}],"totalResults":"3","Response":"True"})";
const std::string TMDB_MATRIX = R"json({"page":1,"results":[
    {"id":603,"original_title":"The Matrix","release_date":"1999-03-31","title":"The Matrix"},
    {"id":14543,"original_title":"The Matrix Revisited","release_date":"2001-11-19","title":"The Matrix Revisited"},
    {"id":999999,"original_title":"La Matrice","release_date":"","title":"The Matrix (Remake)"}],"total_results":3})json";
const std::string SUGGEST_MATRIX = R"({"d":[
    {"id":"tt0133093","l":"The Matrix","q":"feature","qid":"movie","y":1999},
    {"id":"tt0106062","l":"The Matrix","q":"TV movie","qid":"tvMovie","y":1993},
    {"id":"tt30749809","l":"The Matrix","q":"TV series","qid":"tvSeries","y":1999,"yr":"1999-2001"},
    {"id":"nm0000206","l":"Keanu Reeves","rank":40},{"id":"/imdbpicks/matrix","l":"Matrix list"}],"v":1})";
const std::string INCEPTION = R"({"Title":"Inception","Year":"2010","Runtime":"148 min",
    "Genre":"Action, Adventure, Sci-Fi","Director":"Christopher Nolan","Plot":"A thief who steals corporate secrets.",
    "Language":"English, Japanese, French","Country":"United States, United Kingdom","imdbRating":"8.8",
    "imdbVotes":"2,345,678","imdbID":"tt1375666","Type":"movie","Response":"True"})";

/** Answers without a network, and remembers what it was asked. */
struct FakeSite {
    std::map<std::string, std::string> answers; // by a part of the address
    std::vector<std::string> urls, authorizations;

    Fetcher fetcher() {
        return [this](const std::string &url, const std::string &authorization) {
            urls.push_back(url);
            authorizations.push_back(authorization);
            for (const auto &[part, answer] : answers) {
                if (url.find(part) != std::string::npos) {
                    return answer;
                }
            }
            throw HttpStatusError("test", 404);
        };
    }
};

void testNames() {
    ReleaseNameParser parser({}, {}, 2027);
    auto parse = [](const ReleaseNameParser &with, const std::string &name) {
        std::optional<MovieTitle> title = with.parse(name);
        return !title ? "none" : title->title + "|" + (title->year ? std::to_string(*title->year) : "");
    };
    for (const auto &[name, expected] : std::vector<std::pair<std::string, std::string>>{
             {"The.Matrix.1999.REMASTERED.1080p.BluRay.x264-GROUP", "The Matrix|1999"},
             {"Blade.Runner.2049.2017.2160p.UHD.BluRay.x265-GRP", "Blade Runner 2049|2017"},
             {"Blade.Runner.2049.1080p.BluRay.x264-GRP", "Blade Runner 2049|"},
             {"1917.2019.1080p.WEB-DL.H264-GRP", "1917|2019"},
             {"1917.1080p.BluRay.x264-GRP", "1917|"},
             {"2001.A.Space.Odyssey.1968.1080p.BluRay.x264-GRP", "2001 A Space Odyssey|1968"},
             {"Inception.1080p.BluRay.x264-GRP", "Inception|"},
             {"Le.Fabuleux.Destin.d.Amelie.Poulain.2001.FRENCH.1080p.BluRay.x264-GRP", "Le Fabuleux Destin d Amelie Poulain|2001"},
             {"Das.Boot.1981.GERMAN.DC.720p.BluRay.x264-GRP", "Das Boot|1981"},
             {"Step.Up.3D.2010.1080p.BluRay.x264-GRP", "Step Up 3D|2010"},
             {"Some_Movie_2015_PROPER_720p_HDTV_x264-GRP", "Some Movie|2015"},
             {"Movie.2024.2160p.WEB-DL.DDP5.1.HDR.HEVC-GRP", "Movie|2024"},
             {"Fast.and.Furious.2009.EXTENDED.1080p.BluRay.x264-GRP", "Fast and Furious|2009"},
             {"Show.Name.S01E02.720p.HDTV.x264-GRP", "none"},
             {"Show.Name.S01.1080p.WEB.H264-GRP", "none"},
             {"Show.Name.S01E01E02.1080p.WEB.H264-GRP", "none"},
             {"Show.Name.1x02.HDTV.XviD-GRP", "none"},
             {"Show.Name.2024.01.31.720p.WEB.H264-GRP", "none"},
             {"Some.Random.Directory-GRP", "none"},
             {"", "none"}}) {
        CHECK_EQUAL(name + " " + parse(parser, name), name + " " + expected);
    }
    ReleaseNameParser withTag({Pattern("mycustomtag", true)}, {}, 2027), filtered({}, {"Directors"}, 2027);
    CHECK_EQUAL(parse(withTag, "Some.Movie.MYCUSTOMTAG.x264-GRP"), "Some Movie|");
    CHECK_EQUAL(parse(filtered, "Some.Movie.Directors.2010.1080p.BluRay.x264-GRP"), "Some Movie|2010");
}

void testScores() {
    Scoring scoring{90, true, false}, low{80, true, false}, strict{90, false, false}, tv{90, true, true};
    using Found = std::vector<FoundMovie>;
    auto score = [&](const MovieTitle &wanted, const FoundMovie &found) { return scoring.score(wanted, found).value_or(-1); };
    auto select = [](const Scoring &with, const MovieTitle &wanted, const Found &found) {
        auto match = with.select(wanted, found);
        return match ? match->candidate.id : "";
    };
    CHECK_EQUAL(score({"Mission Impossible Dead Reckoning Part One", 2023},
                      {"tt1", "Mission: Impossible - Dead Reckoning Part One", 2023}), 100);
    CHECK_EQUAL(score({"Fast and Furious", 2009}, {"tt1", "Fast & Furious", 2009}), 100);
    CHECK_EQUAL(score({"Schindlers List", 1993}, {"tt1", "Schindler's List", 1993}), 100);
    CHECK_EQUAL(score({"Matrix", 1999}, {"tt1", "The Matrix", 1999}), 100);
    CHECK_EQUAL(score({"Le Fabuleux Destin d Amelie Poulain", 2001}, {"tt1", "Le fabuleux destin d'Amélie Poulain", 2001}), 100);
    CHECK_EQUAL(score({"Dune", 2021}, {"tt1", "Dune", 1984}), -1);
    CHECK_EQUAL(score({"X", 2000}, {"tt1", "X", std::nullopt}), -1);
    CHECK_EQUAL(score({"Some Movie", 2020}, {"tt1", "Some Movie", 2019}), 80);
    CHECK_EQUAL(select(scoring, {"Some Movie", 2020}, {{"tt1", "Some Movie", 2019}}), "");
    CHECK_EQUAL(select(low, {"Some Movie", 2020}, {{"tt1", "Some Movie", 2019}}), "tt1");
    CHECK_EQUAL(select(scoring, {"The Movie", 2010}, {{"tt1", "The Movie", 2010}, {"tt2", "The Movie", 2010}}), "");
    CHECK_EQUAL(select(scoring, {"The Movie", 2010}, {{"tt1", "The Movie", 2010}, {"tt1", "Movie, The", 2010}}), "tt1");
    CHECK_EQUAL(score({"The Matrix", 1999}, {"tt1", "The Matrix", 1999, FoundMovie::Other}), -1);
    CHECK_EQUAL(score({"The Matrix", 1999}, {"tt1", "The Matrix", 1999, FoundMovie::TvMovie}), -1);
    CHECK_EQUAL(tv.score({"The Matrix", 1999}, {"tt1", "The Matrix", 1999, FoundMovie::TvMovie}).value_or(-1), 100);
    CHECK_EQUAL(select(scoring, {"The Matrix", 1999}, {{"tt1", "The Matrix Revisited", 1999}}), "");
    Found inception{{"tt1375666", "Inception", 2010}, {"tt9", "Inception: The Cobol Job", 2010}};
    CHECK_EQUAL(select(scoring, {"Inception", std::nullopt}, inception), "tt1375666");
    CHECK_EQUAL(select(strict, {"Inception", std::nullopt}, inception), "");
    CHECK_EQUAL(select(scoring, {"Inception", std::nullopt}, {{"tt1", "Inception", 2010}, {"tt2", "Inception", 1990}}), "");
}

void testSources() {
    FakeSite site{{{"omdbapi.com", OMDB_MATRIX}, {"/3/search/movie", TMDB_MATRIX},
                   {"/3/movie/603/external_ids", R"({"id":603,"imdb_id":"tt0133093"})"}, {"/suggestion/", SUGGEST_MATRIX}}, {}, {}};
    auto omdb = omdbSource("key1", site.fetcher()).search({"The Matrix & Co", 1999});
    CHECK_EQUAL(omdb.size(), 3u);
    CHECK_EQUAL(site.urls.back(), "https://www.omdbapi.com/?apikey=key1&type=movie&s=The+Matrix+%26+Co&y=1999");
    MovieSource tmdb = tmdbSource("key2", site.fetcher());
    auto found = tmdb.search({"The Matrix", 1999});
    CHECK_EQUAL(found.size(), 4u); // one has two titles
    CHECK(site.urls.back().starts_with("https://api.themoviedb.org/3/search/movie?"));
    CHECK(site.urls.back().find("api_key=key2") != std::string::npos);
    CHECK_EQUAL(tmdb.imdbId(found.at(0)), "tt0133093");
    tmdbSource("eyJtoken", site.fetcher()).search({"The Matrix", std::nullopt});
    CHECK(site.urls.back().find("eyJtoken") == std::string::npos);
    CHECK_EQUAL(site.authorizations.back(), "Bearer eyJtoken");
    auto suggested = suggestSource(site.fetcher()).search({"The Matrix", 1999});
    CHECK_EQUAL(suggested.size(), 3u);
    CHECK(suggested.at(1).type == FoundMovie::TvMovie && suggested.at(2).type == FoundMovie::Other);
    CHECK(site.urls.back().ends_with("/suggestion/x/the%20matrix%201999.json"));

    auto search = [&](MovieSource source, int perMinute) {
        return std::make_unique<MovieSearch>(std::move(source), Scoring(), ReleaseNameParser({}, {}, 2027), 60000, 60000,
                                             std::make_shared<RateLimit>(perMinute));
    };
    const std::string release = "The.Matrix.1999.1080p.BluRay.x264-GRP";
    for (const MovieSource &source : {omdbSource("k", site.fetcher()), tmdb, suggestSource(site.fetcher())}) {
        auto outcome = search(source, 10)->byRelease(release);
        CHECK_EQUAL(outcome.id, "tt0133093");
        CHECK_EQUAL(outcome.score, 100);
    }
    auto limited = search(suggestSource(site.fetcher()), 1);
    size_t asked = site.urls.size();
    CHECK_EQUAL(limited->byRelease(release).id, "tt0133093");
    CHECK_EQUAL(limited->byRelease(release).id, "tt0133093"); // remembered
    CHECK_EQUAL(site.urls.size(), asked + 1);
    CHECK(limited->byRelease("Dune.2021.1080p-GRP").status == MovieSearch::Outcome::Busy);
    CHECK_EQUAL(search(omdbSource("k", site.fetcher()), 9)->byTitle("the matrix").id, "tt0133093");
    CHECK_EQUAL(search(omdbSource("k", site.fetcher()), 9)->byTitle("matrix 1999").id, "tt0133093");

    site.answers = {{"", R"({"Response":"False","Error":"Movie not found!"})"}};
    CHECK(omdbSource("key1", site.fetcher()).search({"Nothing", std::nullopt}).empty());
    site.answers = {{"", R"({"Response":"False","Error":"Invalid API key!"})"}};
    CHECK_THROWS(omdbSource("key1", site.fetcher()).search({"X", 2000}), std::runtime_error);
    site.answers = {{"", "<html>blocked</html>"}};
    CHECK_THROWS(omdbSource("key1", site.fetcher()).search({"X", 2000}), std::runtime_error);
    CHECK_THROWS(suggestSource(site.fetcher()).search({"X", 2000}), std::runtime_error);
}

void testDetails() {
    FakeSite site{{{"", INCEPTION}}, {}, {}};
    bool isBusy = false;
    OmdbDetails details("key1", site.fetcher(), 60000, 60000, std::make_shared<RateLimit>(2));
    std::optional<Movie> movie = details.get("tt1375666", isBusy);
    CHECK(movie.has_value());
    CHECK_EQUAL(site.urls.back(), "https://www.omdbapi.com/?apikey=key1&i=tt1375666&plot=short");
    CHECK_EQUAL(movie->title, "Inception");
    CHECK_EQUAL(movie->language, "English|Japanese|French");
    CHECK_EQUAL(movie->genres, "Action|Adventure|Sci-Fi");
    CHECK_EQUAL(movie->year.value_or(0), 2010);
    CHECK_EQUAL(movie->rating.value_or(0), 88);
    CHECK_EQUAL(movie->votes.value_or(0), 2345678);
    CHECK_EQUAL(movie->runtime.value_or(0), 148);
    CHECK(details.get("tt1375666", isBusy) && site.urls.size() == 1);
    CHECK(!details.get("not-an-id", isBusy) && site.urls.size() == 1);
    site.answers[""] = replaced(INCEPTION, "\"movie\"", "\"series\"");
    CHECK(!details.get("tt0903747", isBusy) && !isBusy);
    CHECK(!details.get("tt0903748", isBusy) && isBusy);
    Movie unknown = OmdbDetails::movieFrom(Json::parse(R"({"Title":"Am\u00e9lie","Year":"N/A","Runtime":"N/A","Plot":"N/A",
            "imdbRating":"N/A","imdbVotes":"N/A"})"));
    CHECK_EQUAL(unknown.title, "Amelie");
    CHECK_EQUAL(unknown.plot, "N|A");
    CHECK(!unknown.year && !unknown.rating && !unknown.votes && !unknown.runtime);
    CHECK_EQUAL(imdbIdIn("https://www.imdb.com/title/tt0133093/reference"), "tt0133093");
    CHECK_EQUAL(imdbIdIn("https://www.imdb.com/name/nm0000206"), "");
}

void testShows() {
    auto parse = [](const std::string &text) {
        ShowQuery query = ShowQuery::parse(text);
        return query.title + "|" + query.year + "|" + query.country + "|" + std::to_string(query.season) + "|"
                + std::to_string(query.episode);
    };
    CHECK_EQUAL(parse("Some.Show.S01E02.720p.HDTV.x264-GRP"), "Some.Show|||1|2");
    CHECK_EQUAL(parse("Some.Show.2005.UK.S03.1080p-GRP"), "Some.Show|2005|GB|3|-1");
    CHECK_EQUAL(parse("some show us 1x02"), "some show||US|1|2");
    CHECK_EQUAL(parse("Us and Them"), "Us and Them|||-1|-1");
    CHECK_EQUAL(parse("Game of Thrones"), "Game of Thrones|||-1|-1");

    Json results = Json::parse(R"([{"score":1,"show":{"id":1,"premiered":"1990-01-02","network":{"country":{"code":"US"}}}},
            {"score":1,"show":{"id":2,"premiered":"2005-01-02","network":null,"webChannel":{"country":{"code":"GB"}}}},
            {"score":1,"show":{"id":3,"premiered":"2006-01-02","network":{"country":null}}}])");
    CHECK_EQUAL(bestShow(results, ShowQuery::parse("x")), "1");
    CHECK_EQUAL(bestShow(results, ShowQuery::parse("x 2005")), "2");
    CHECK_EQUAL(bestShow(results, ShowQuery::parse("x uk")), "2");
    CHECK_EQUAL(bestShow(results, ShowQuery::parse("x 2006 us")), "3");
    CHECK_EQUAL(bestShow(results, ShowQuery::parse("x 1999")), "");
    CHECK_EQUAL(bestShow(Json::parse("[]"), ShowQuery::parse("x")), "");

    Json json = Json::parse(R"({"id":82,"url":"https://www.tvmaze.com/shows/82/x","name":"A Show","type":"Scripted",
            "language":"English","genres":["Drama","Fantasy"],"status":"Ended","runtime":60,"premiered":"2011-04-17",
            "network":{"name":"HBO","country":{"name":"United States","code":"US"}},"summary":"<p>A <b>show</b> &amp; more.</p>",
            "_links":{"previousepisode":{"href":"https://api.tvmaze.com/episodes/9"}},"_embedded":{"episodes":[
            {"id":4,"url":"u4","name":"Two","season":1,"number":2,"airstamp":"2011-04-25T01:00:00+00:00","runtime":61,"summary":null},
            {"id":5,"url":"u5","name":"Other","season":2,"number":2,"airstamp":null,"runtime":null}]}})");
    Show show = showFrom(json, ShowQuery::parse("a show s01e02"));
    CHECK_EQUAL(show.summary, "A show & more.");
    CHECK_EQUAL(show.episodes.size(), 1u);
    CHECK_EQUAL(episodeLink(json, "previousepisode"), "https://api.tvmaze.com/episodes/9");
    CHECK_EQUAL(episodeLink(json, "nextepisode"), "");
    CHECK_EQUAL(toJson(keptShow(toJson(show))).print(), toJson(show).print());
    ShowDates dates("yyyy-MM-dd", "EEEE, HH:mm", "-05:00");
    Values values = dates.valuesOf(show);
    CHECK_EQUAL(values["genres"], "Drama | Fantasy");
    CHECK_EQUAL(values["premiered"], "2011-04-17");
    CHECK_EQUAL(values["epnumber"], "02");
    CHECK_EQUAL(values["epairdate"], "2011-04-24");
    CHECK_EQUAL(values["epairtime"], "Sunday, 20:00");
    if (std::filesystem::exists("/usr/share/zoneinfo/tzdata.zi")) {
        values = ShowDates("yyyy-MM-dd", "HH:mm", "Europe/Oslo").valuesOf(show);
        CHECK_EQUAL(values["epairdate"] + values["epairtime"], "2011-04-2503:00");
    }
    CHECK_THROWS(ShowDates("yyyy", "HH", "Nowhere/Town"), std::runtime_error);

    auto age = [](const char *from, const char *to) { return ShowDates::age(isoTime(from).value(), isoTime(to).value()); };
    CHECK_EQUAL(age("2020-01-31T10:00:00Z", "2021-03-01T12:30:00Z"), "1y1m1d 2h30m");
    CHECK_EQUAL(age("2021-03-20", "2021-03-01"), "2w5d");
    CHECK(!isoTime("2021-02-30") && !isoTime("soon"));
}

void testServers() {
    auto servers = serversInXml("<?xml version=\"1.0\"?>\n<settings><servers>\n"
            "<server url=\"http://a.test/upload.php\" lat=\"48.8566\" lon=\"2.3522\" name=\"Paris &gt; Nord\" country=\"France\" "
            "cc=\"FR\" sponsor=\"M&amp;M &#233;\" id=\"12\" host=\"a.test:8080\" />\n"
            "<server url=\"b\" lat=\"x\" lon=\"1\" id=\"3\"/><server lat='1' lon='-1'/><server lat='1' lon='-1.5' url='c'/>"
            "</servers></settings><server url=");
    CHECK_EQUAL(servers.size(), 2u);
    CHECK_EQUAL(servers.at(0).name + servers.at(0).sponsor, "Paris > NordM&M é");
    CHECK_EQUAL(servers.at(0).id, 12);
    CHECK_EQUAL(servers.at(1).location.longitude, -1.5);
    CHECK_EQUAL(int(servers.at(0).location.kilometersTo({51.5074, -0.1278})), 343);
    CHECK_EQUAL(servers.at(0).location.kilometersTo(servers.at(0).location) < 0.1, true);
    auto near = serversInJson(R"([{"url":"u","id":"7","lat":"1.5","lon":"2","distance":12.5,"sponsor":"S"},{"id":8},3,
            {"url":"v","lat":"north"},{"url":"w"}])");
    CHECK_EQUAL(near.size(), 2u);
    CHECK_EQUAL(near.at(0).kilometers.value_or(0), 12.5);
    CHECK(!near.at(1).kilometers && !near.at(1).location.isKnown());
    CHECK(serversInJson("<html>").empty() && serversInJson("{}").empty());
}

} // namespace

void testLookup() {
    testServers();
    testNames();
    testScores();
    testSources();
    testDetails();
    testShows();
    CHECK_EQUAL(withoutAccents("Amélie, Ångström &"), "Amelie, Angstrom &");
    CHECK_EQUAL(wrapped("aaa bbb ccc", 7), "aaa bbb\nccc");
}
