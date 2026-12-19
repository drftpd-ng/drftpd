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
package org.drftpd.imdb.master;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** OMDb details and title search (omdb.apikey). No network: a fake fetcher returns canned answers. */
class OmdbDetailsTest {
    /** Placeholder, not a real key */
    static final String KEY = "placeholderKey42";
    private static final long DAY = 24L * 60 * 60 * 1000;

    static final String INCEPTION = """
            {"Title":"Inception","Year":"2010","Rated":"PG-13","Released":"16 Jul 2010","Runtime":"148 min",
             "Genre":"Action, Adventure, Sci-Fi","Director":"Christopher Nolan","Writer":"Christopher Nolan",
             "Actors":"Leonardo DiCaprio, Joseph Gordon-Levitt","Plot":"A thief who steals corporate secrets.",
             "Language":"English, Japanese, French","Country":"United States, United Kingdom",
             "imdbRating":"8.8","imdbVotes":"2,345,678","imdbID":"tt1375666","Type":"movie","Response":"True"}
            """;

    private static final String MATRIX = """
            {"Title":"The Matrix","Year":"1999","Runtime":"136 min","Genre":"Action, Sci-Fi",
             "Director":"Lana Wachowski, Lilly Wachowski","Plot":"A hacker learns the truth.",
             "Language":"English","Country":"United States, Australia","imdbRating":"7.0","imdbVotes":"999",
             "imdbID":"tt0133093","Type":"movie","Response":"True"}
            """;

    private static final String ALL_NA = """
            {"Title":"Am\\u00e9lie","Year":"N/A","Runtime":"N/A","Genre":"N/A","Director":"N/A","Plot":"N/A",
             "Language":"N/A","Country":"N/A","imdbRating":"N/A","imdbVotes":"N/A","imdbID":"tt0211915",
             "Type":"movie","Response":"True"}
            """;

    private static final String SERIES = """
            {"Title":"Breaking Bad","Year":"2008\\u20132013","Runtime":"49 min","imdbRating":"9.5",
             "imdbVotes":"2,100,000","imdbID":"tt0903747","Type":"series","Response":"True"}
            """;

    static final String NOT_FOUND = "{\"Response\":\"False\",\"Error\":\"Movie not found!\"}";

    /** Answers every request with the same body and records the URIs */
    static final class FakeFetcher implements OmdbDetails.Fetcher {
        final List<URI> uris = new ArrayList<>();
        String body;

        FakeFetcher(String body) {
            this.body = body;
        }

        @Override
        public String get(URI uri) {
            uris.add(uri);
            return body;
        }
    }

    static OmdbDetails details(OmdbDetails.Fetcher fetcher, AtomicLong clock) {
        // no request limit, except in the tests of the limit
        return new OmdbDetails(KEY, fetcher, clock::get, Integer.MAX_VALUE);
    }

    static OmdbDetails details(OmdbDetails.Fetcher fetcher) {
        return details(fetcher, new AtomicLong());
    }

    @Test
    void fullMovieIsMappedToThePluginFormats() {
        OmdbDetails.Details d = details(new FakeFetcher(INCEPTION)).get("tt1375666");
        assertNotNull(d);
        assertEquals("Inception", d.title());
        assertEquals(2010, d.year());
        assertEquals("English|Japanese|French", d.language());
        assertEquals("United States|United Kingdom", d.country());
        assertEquals("Christopher Nolan", d.director());
        assertEquals("Action|Adventure|Sci-Fi", d.genres());
        assertEquals("A thief who steals corporate secrets.", d.plot());
        assertEquals(88, d.rating());
        assertEquals(2345678, d.votes());
        assertEquals(148, d.runtime());
    }

    @Test
    void severalDirectorsAndWholeRating() {
        OmdbDetails.Details d = details(new FakeFetcher(MATRIX)).get("tt0133093");
        assertNotNull(d);
        assertEquals("The Matrix", d.title());
        assertEquals("Lana Wachowski|Lilly Wachowski", d.director());
        assertEquals("English", d.language());
        assertEquals(70, d.rating());
        assertEquals(999, d.votes());
    }

    @Test
    void notAvailableValuesUseThePluginMarkers() {
        OmdbDetails.Details d = details(new FakeFetcher(ALL_NA)).get("tt0211915");
        assertNotNull(d);
        // accents are dropped, as the old scraping (HttpUtils.htmlToString) did
        assertEquals("Amelie", d.title());
        assertNull(d.year());
        assertEquals("N|A", d.language());
        assertEquals("N|A", d.country());
        assertEquals("N|A", d.director());
        assertEquals("N|A", d.genres());
        assertEquals("N|A", d.plot());
        assertNull(d.rating());
        assertNull(d.votes());
        assertNull(d.runtime());
    }

    @Test
    void seriesEpisodesAndGamesAreNotMovies() {
        assertNull(details(new FakeFetcher(SERIES)).get("tt0903747"));
        assertNull(details(new FakeFetcher(INCEPTION.replace("\"movie\"", "\"episode\""))).get("tt1375666"));
        assertNull(details(new FakeFetcher(INCEPTION.replace("\"movie\"", "\"game\""))).get("tt1375666"));
    }

    @Test
    void incorrectOrUnknownIdIsNotFound() {
        OmdbDetails incorrect = details(new FakeFetcher("{\"Response\":\"False\",\"Error\":\"Incorrect IMDb ID.\"}"));
        assertNull(incorrect.get("tt0000001"));
        assertEquals(0, incorrect.warnedMessages());
        OmdbDetails unknown = details(new FakeFetcher(NOT_FOUND));
        assertNull(unknown.get("tt0000001"));
        assertEquals(0, unknown.warnedMessages());
        FakeFetcher f = new FakeFetcher(INCEPTION);
        OmdbDetails d = details(f);
        assertNull(d.get("not-an-id"));
        assertNull(d.get(null));
        assertTrue(f.uris.isEmpty(), "no request for something that is not an IMDB id");
    }

    @Test
    void invalidKeyAndLimitAreNotFoundAndLoggedOnceWithoutTheKey() {
        for (String error : List.of("Invalid API key!", "Request limit reached!")) {
            FakeFetcher f = new FakeFetcher("{\"Response\":\"False\",\"Error\":\"" + error + "\"}");
            OmdbDetails d = details(f);
            IOException e = assertThrows(IOException.class, () -> d.fetch("tt1375666"));
            assertTrue(e.getMessage().contains(error), e.getMessage());
            assertFalse(e.getMessage().contains(KEY), e.getMessage());
            assertNull(d.get("tt1375666"));
            assertNull(d.get("tt1375666"));
            // logged once per distinct message, and not cached: the next call asks again
            assertEquals(1, d.warnedMessages());
            assertEquals(3, f.uris.size());
            // same for the title search
            assertNull(d.searchId("inception"));
            assertEquals(2, d.warnedMessages());
        }
    }

    @Test
    void fetcherFailureIsNotFound() {
        OmdbDetails d = details(uri -> {
            throw new IOException("www.omdbapi.com: HTTP 503");
        });
        assertNull(d.get("tt1375666"));
        assertNull(d.get("tt0133093"));
        assertEquals(1, d.warnedMessages());
        assertNull(details(new FakeFetcher("<html>not json</html>")).get("tt1375666"));
    }

    @Test
    void detailsRequestGoesToTheFixedHostWithEncodedIdAndShortPlot() {
        FakeFetcher f = new FakeFetcher(INCEPTION);
        details(f).get("tt1375666");
        URI uri = f.uris.get(0);
        assertEquals("https", uri.getScheme());
        assertEquals("www.omdbapi.com", uri.getHost());
        assertEquals("/", uri.getRawPath());
        assertEquals("apikey=" + KEY + "&i=tt1375666&plot=short", uri.getRawQuery());
        // whatever the id, it cannot add parameters
        String raw = details(f).detailsUri("tt1&x=1 #").getRawQuery();
        assertTrue(raw.contains("i=tt1%26x%3D1+%23"), raw);
        assertTrue(raw.endsWith("&plot=short"), raw);
    }

    @Test
    void searchRequestIsEncodedAndAsksForMovies() {
        OmdbDetails d = details(new FakeFetcher(NOT_FOUND));
        assertEquals("apikey=" + KEY + "&s=fast+%26+furious&type=movie",
                d.searchUri("fast & furious", null).getRawQuery());
        assertEquals("apikey=" + KEY + "&s=inception&type=movie&y=2010",
                d.searchUri("inception", 2010).getRawQuery());
        assertEquals("www.omdbapi.com", d.searchUri("x", null).getHost());
        assertEquals("https", d.searchUri("x", null).getScheme());
    }

    @Test
    void cacheKeepsFoundAndNotFoundIds() {
        FakeFetcher f = new FakeFetcher(INCEPTION);
        AtomicLong clock = new AtomicLong();
        OmdbDetails d = details(f, clock);
        OmdbDetails.Details first = d.get("tt1375666");
        assertEquals(first, d.get("tt1375666"));
        assertEquals(1, f.uris.size());
        // a miss is kept for 60 minutes
        f.body = SERIES;
        assertNull(d.get("tt0903747"));
        assertNull(d.get("tt0903747"));
        assertEquals(2, f.uris.size());
        clock.addAndGet(OmdbDetails.NOT_FOUND_MILLIS);
        assertNull(d.get("tt0903747"));
        assertEquals(3, f.uris.size());
        // a hit for 7 days
        f.body = INCEPTION;
        clock.addAndGet(7 * DAY - OmdbDetails.NOT_FOUND_MILLIS - 1);
        assertNotNull(d.get("tt1375666"));
        assertEquals(3, f.uris.size());
        clock.addAndGet(1);
        assertNotNull(d.get("tt1375666"));
        assertEquals(4, f.uris.size());
    }

    @Test
    void cacheIsBounded() {
        OmdbDetails d = details(new FakeFetcher(NOT_FOUND));
        for (int i = 0; i < OmdbDetails.MAX_ENTRIES + 5; i++) {
            d.get(String.format("tt%07d", i));
        }
        assertEquals(OmdbDetails.MAX_ENTRIES, d.cacheSize());
    }

    @Test
    void runtimeIsInMinutes() {
        assertEquals(148, OmdbDetails.runtime("148 min"));
        assertEquals(148, OmdbDetails.runtime("2 h 28 min"));
        assertEquals(148, OmdbDetails.runtime("2h 28min"));
        assertEquals(120, OmdbDetails.runtime("2h"));
        assertEquals(120, OmdbDetails.runtime("2 hours"));
        assertEquals(60, OmdbDetails.runtime("1 h"));
        assertEquals(90, OmdbDetails.runtime("90 min"));
        assertEquals(90, OmdbDetails.runtime(" 90 "));
        assertEquals(5, OmdbDetails.runtime("5 minutes"));
        assertNull(OmdbDetails.runtime(null));
        assertNull(OmdbDetails.runtime(""));
        assertNull(OmdbDetails.runtime("N/A"));
        assertNull(OmdbDetails.runtime("long"));
        assertNull(OmdbDetails.runtime("2 days"));
    }

    @Test
    void hoursAndMinutesRuntimeIsMappedToMinutes() {
        OmdbDetails.Details d = details(new FakeFetcher(INCEPTION.replace("148 min", "2 h 28 min")))
                .get("tt1375666");
        assertNotNull(d);
        assertEquals(148, d.runtime());
        assertEquals(2345678, d.votes());
    }

    @Test
    void requestsAreLimitedPerMinuteWithoutCachingTheRefusal() {
        FakeFetcher f = new FakeFetcher(INCEPTION);
        AtomicLong clock = new AtomicLong();
        OmdbDetails d = new OmdbDetails(KEY, f, clock::get, 3);
        d.get("tt0000001");
        d.get("tt0000002");
        d.get("tt0000003");
        assertThrows(OmdbDetails.Busy.class, () -> d.get("tt0000004"));
        assertThrows(OmdbDetails.Busy.class, () -> d.searchId("inception"));
        assertEquals(3, f.uris.size(), "no request past the limit");
        // cache hits cost nothing
        assertNotNull(d.get("tt0000001"));
        assertEquals(3, f.uris.size());
        // the refusal was not cached: once the minute is over the lookup is made
        clock.addAndGet(OmdbDetails.WINDOW_MILLIS);
        assertNotNull(d.get("tt0000004"));
        assertEquals(4, f.uris.size());
        assertEquals(4, d.cacheSize());
    }

    @Test
    void searchAndDetailsShareTheLimitAndTheKeyIsNeverInTheException() {
        FakeFetcher f = new FakeFetcher(NOT_FOUND);
        OmdbDetails d = new OmdbDetails(KEY, f, new AtomicLong()::get, 2);
        assertNull(d.searchId("a title"));
        assertNull(d.get("tt0000001"));
        OmdbDetails.Busy e = assertThrows(OmdbDetails.Busy.class, () -> d.searchId("another title"));
        assertFalse(String.valueOf(e.getMessage()).contains(KEY));
        // the first (not found) answers are still cached
        assertNull(d.searchId("a title"));
        assertNull(d.get("tt0000001"));
    }

    private static Properties props(String... kv) {
        Properties p = new Properties();
        for (int i = 0; i < kv.length; i += 2) {
            p.setProperty(kv[i], kv[i + 1]);
        }
        return p;
    }

    @Test
    void keyIsReadAndTrimmed() {
        List<String> warnings = new ArrayList<>();
        assertEquals(KEY, OmdbDetails.resolveKey(props(OmdbDetails.KEY, " " + KEY + " "), warnings::add));
        assertNull(OmdbDetails.resolveKey(props(OmdbDetails.KEY, "  "), warnings::add));
        assertNull(OmdbDetails.resolveKey(props(), warnings::add));
        assertNull(OmdbDetails.fromConfig(props(), warnings::add));
        assertNotNull(OmdbDetails.fromConfig(props(OmdbDetails.KEY, KEY), warnings::add));
        assertTrue(warnings.isEmpty(), warnings.toString());
    }

    @Test
    void invalidKeyIsReportedByNameAndTreatedAsUnset() {
        List<String> warnings = new ArrayList<>();
        String bad = "bad key&x=" + KEY;
        assertNull(OmdbDetails.resolveKey(props(OmdbDetails.KEY, bad), warnings::add));
        assertNull(OmdbDetails.fromConfig(props(OmdbDetails.KEY, bad), warnings::add));
        assertEquals(2, warnings.size());
        for (String w : warnings) {
            assertTrue(w.startsWith(OmdbDetails.KEY + " "), w);
            assertFalse(w.contains(KEY), w);
            assertFalse(w.contains("bad key"), w);
        }
    }

    private static JsonArray results(String json) {
        return JsonParser.parseString(json).getAsJsonArray();
    }

    @Test
    void pickPrefersAnExactNormalizedTitleElseTheFirstMovie() {
        JsonArray r = results("""
                [{"Title":"The Matrix Reloaded","Year":"2003","imdbID":"tt0234215","Type":"movie"},
                 {"Title":"The Matrix","Year":"1999","imdbID":"tt0133093","Type":"movie"}]
                """);
        assertEquals("tt0133093", OmdbDetails.pick(r, "the matrix"));
        assertEquals("tt0133093", OmdbDetails.pick(r, "THE  MATRIX!"));
        // no exact title: the first result, as the old imdb.com/find scraping did
        assertEquals("tt0234215", OmdbDetails.pick(r, "matrix"));
        assertEquals("tt0211915", OmdbDetails.pick(results("""
                [{"Title":"Le fabuleux destin d'Am\\u00e9lie Poulain","imdbID":"tt0211915","Type":"movie"}]
                """), "le fabuleux destin d amelie poulain"));
        // results that are not movies or have no valid id are skipped
        assertEquals("tt0133093", OmdbDetails.pick(results("""
                [{"Title":"The Matrix","imdbID":"tt0106062","Type":"series"},
                 {"Title":"The Matrix","imdbID":"bogus","Type":"movie"},
                 {"Title":"The Matrix","imdbID":"tt0133093","Type":"movie"}]
                """), "the matrix"));
        assertNull(OmdbDetails.pick(new JsonArray(), "the matrix"));
    }

    /** Answers search requests with one body and details requests with another */
    private static final class RoutingFetcher implements OmdbDetails.Fetcher {
        final List<URI> uris = new ArrayList<>();
        final List<String> searchBodies;
        int searches;

        RoutingFetcher(String... searchBodies) {
            this.searchBodies = List.of(searchBodies);
        }

        @Override
        public String get(URI uri) {
            uris.add(uri);
            if (uri.getRawQuery().contains("&s=")) {
                return searchBodies.get(Math.min(searches++, searchBodies.size() - 1));
            }
            return INCEPTION;
        }
    }

    @Test
    void searchWithAYearSendsItAndFallsBackToTheWholeText() {
        String found = """
                {"Search":[{"Title":"Inception","Year":"2010","imdbID":"tt1375666","Type":"movie"}],
                 "totalResults":"1","Response":"True"}
                """;
        RoutingFetcher f = new RoutingFetcher(found);
        assertEquals("tt1375666", details(f).searchId("inception 2010"));
        assertEquals("apikey=" + KEY + "&s=inception&type=movie&y=2010", f.uris.get(0).getRawQuery());

        // "blade runner 2049": nothing in 2049, so the whole text is searched without a year
        RoutingFetcher g = new RoutingFetcher(NOT_FOUND, found);
        assertEquals("tt1375666", details(g).searchId("blade runner 2049"));
        assertEquals(2, g.uris.size());
        assertTrue(g.uris.get(0).getRawQuery().endsWith("&s=blade+runner&type=movie&y=2049"));
        assertTrue(g.uris.get(1).getRawQuery().endsWith("&s=blade+runner+2049&type=movie"));

        // a year alone is a title
        RoutingFetcher h = new RoutingFetcher(found);
        details(h).searchId("2012");
        assertTrue(h.uris.get(0).getRawQuery().endsWith("&s=2012&type=movie"));
    }

    @Test
    void searchNotFoundIsCachedAndNotLogged() {
        RoutingFetcher f = new RoutingFetcher(NOT_FOUND);
        OmdbDetails d = details(f);
        assertNull(d.searchId("no such movie"));
        assertNull(d.searchId("No  Such Movie"));
        assertEquals(1, f.uris.size());
        assertEquals(0, d.warnedMessages());
        assertNull(d.searchId("  "));
        assertEquals(1, f.uris.size());
    }

    @Test
    void readCappedRefusesALargerBody() throws IOException {
        byte[] small = new byte[10];
        assertArrayEquals(small, OmdbDetails.readCapped(new ByteArrayInputStream(small), 10));
        assertThrows(IOException.class, () -> OmdbDetails.readCapped(new ByteArrayInputStream(new byte[11]), 10));
    }

    @Test
    void jdkFetcherRefusesOtherHostsAndPlainHttp() {
        OmdbDetails.JdkFetcher f = new OmdbDetails.JdkFetcher();
        IOException e = assertThrows(IOException.class, () -> f.get(URI.create("https://evil.example/?apikey=" + KEY)));
        assertFalse(e.getMessage().contains(KEY), e.getMessage());
        assertThrows(IOException.class, () -> f.get(URI.create("http://www.omdbapi.com/?apikey=" + KEY)));
    }
}
