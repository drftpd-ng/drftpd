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
package org.drftpd.imdb.master.search;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** OMDb details by IMDB id (omdb.apikey). No network: a fake fetcher returns canned answers. */
class OmdbDetailsTest {
    /** Placeholder, not a real key */
    private static final String KEY = "placeholderKey42";
    private static final String OTHER_KEY = "otherPlaceholder7";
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

    /** Answers every request with the same body and records the URIs */
    static final class FakeFetcher implements HttpFetcher {
        final List<URI> uris = new ArrayList<>();
        String body;

        FakeFetcher(String body) {
            this.body = body;
        }

        @Override
        public String get(URI uri, java.util.Map<String, String> headers) {
            uris.add(uri);
            return body;
        }
    }

    private static OmdbDetails details(HttpFetcher fetcher, AtomicLong clock) {
        return new OmdbDetails(KEY, fetcher, 7 * DAY, 60 * 60 * 1000, clock::get);
    }

    private static OmdbDetails details(HttpFetcher fetcher) {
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
        // accents are dropped, as the old scraping did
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
    void yearRangeKeepsTheFirstYear() {
        String body = INCEPTION.replace("\"Year\":\"2010\"", "\"Year\":\"2010\\u20132012\"");
        assertEquals(2010, details(new FakeFetcher(body)).get("tt1375666").year());
    }

    @Test
    void seriesEpisodesAndGamesAreNotMovies() {
        assertNull(details(new FakeFetcher(SERIES)).get("tt0903747"));
        assertNull(details(new FakeFetcher(INCEPTION.replace("\"movie\"", "\"episode\""))).get("tt1375666"));
        assertNull(details(new FakeFetcher(INCEPTION.replace("\"movie\"", "\"game\""))).get("tt1375666"));
    }

    @Test
    void incorrectOrUnknownIdIsNotFound() {
        assertNull(details(new FakeFetcher("{\"Response\":\"False\",\"Error\":\"Incorrect IMDb ID.\"}")).get("tt0000001"));
        assertNull(details(new FakeFetcher("{\"Response\":\"False\",\"Error\":\"Error getting data.\"}")).get("tt0000001"));
        FakeFetcher f = new FakeFetcher(INCEPTION);
        OmdbDetails d = details(f);
        assertNull(d.get("not-an-id"));
        assertNull(d.get(null));
        assertTrue(f.uris.isEmpty(), "no request for something that is not an IMDB id");
    }

    @Test
    void invalidKeyAndLimitAreNotFoundWithoutTheKey() {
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
        }
    }

    @Test
    void fetcherFailureIsNotFound() {
        OmdbDetails d = details((uri, h) -> {
            throw new IOException("www.omdbapi.com: HTTP 503");
        });
        assertNull(d.get("tt1375666"));
        assertEquals(1, d.warnedMessages());
    }

    @Test
    void requestGoesToTheFixedHostWithEncodedIdAndShortPlot() {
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
    void cachePreventsASecondFetchForTheSameId() {
        FakeFetcher f = new FakeFetcher(INCEPTION);
        AtomicLong clock = new AtomicLong();
        OmdbDetails d = details(f, clock);
        OmdbDetails.Details first = d.get("tt1375666");
        assertEquals(first, d.get("tt1375666"));
        assertEquals(1, f.uris.size());
        // a miss is cached too (search.cache.failed_minutes)
        f.body = SERIES;
        assertNull(d.get("tt0903747"));
        assertNull(d.get("tt0903747"));
        assertEquals(2, f.uris.size());
        // expired after search.cache.days
        f.body = INCEPTION;
        clock.addAndGet(7 * DAY);
        assertNotNull(d.get("tt1375666"));
        assertEquals(3, f.uris.size());
    }

    @Test
    void zeroCacheDaysMeansNoCache() {
        FakeFetcher f = new FakeFetcher(INCEPTION);
        OmdbDetails d = new OmdbDetails(KEY, f, 0, 0, () -> 0L);
        d.get("tt1375666");
        d.get("tt1375666");
        assertEquals(2, f.uris.size());
        assertEquals(0, d.cacheSize());
    }

    private static Properties props(String... kv) {
        Properties p = new Properties();
        for (int i = 0; i < kv.length; i += 2) {
            p.setProperty(kv[i], kv[i + 1]);
        }
        return p;
    }

    @Test
    void omdbApikeyWinsOverSearchOmdbApikey() {
        List<String> warnings = new ArrayList<>();
        assertEquals(KEY, OmdbDetails.resolveKey(
                props(OmdbDetails.KEY, KEY, SearchConfig.OMDB_KEY, OTHER_KEY), warnings::add));
        assertEquals(OTHER_KEY, OmdbDetails.resolveKey(props(SearchConfig.OMDB_KEY, OTHER_KEY), warnings::add));
        assertEquals(OTHER_KEY, OmdbDetails.resolveKey(
                props(OmdbDetails.KEY, "  ", SearchConfig.OMDB_KEY, OTHER_KEY), warnings::add));
        assertNull(OmdbDetails.resolveKey(props(), warnings::add));
        assertTrue(warnings.isEmpty(), warnings.toString());
        // the TMDb key is not an OMDb key, and search.enabled does not matter
        assertNull(OmdbDetails.resolveKey(props(SearchConfig.TMDB_KEY, KEY, SearchConfig.ENABLED, "true"),
                warnings::add));
        assertNotNull(OmdbDetails.fromConfig(props(OmdbDetails.KEY, KEY, SearchConfig.ENABLED, "false"),
                warnings::add));
        assertNull(OmdbDetails.fromConfig(props(), warnings::add));
        assertTrue(warnings.isEmpty(), warnings.toString());
    }

    @Test
    void invalidKeyIsReportedByNameAndTreatedAsUnset() {
        List<String> warnings = new ArrayList<>();
        String bad = "bad key&x=" + KEY;
        assertEquals(OTHER_KEY, OmdbDetails.resolveKey(
                props(OmdbDetails.KEY, bad, SearchConfig.OMDB_KEY, OTHER_KEY), warnings::add));
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).startsWith(OmdbDetails.KEY + " "), warnings.get(0));
        warnings.clear();
        assertNull(OmdbDetails.fromConfig(props(OmdbDetails.KEY, bad), warnings::add));
        assertEquals(1, warnings.size());
        for (String w : warnings) {
            assertFalse(w.contains(KEY), w);
            assertFalse(w.contains("bad key"), w);
        }
    }

    @Test
    void titleSearchWithTheOmdbKeyFindsTheId() {
        FakeFetcher f = new FakeFetcher("""
                {"Search":[{"Title":"Inception","Year":"2010","imdbID":"tt1375666","Type":"movie"}],
                 "totalResults":"1","Response":"True"}
                """);
        ImdbNameSearch search = details(f).createTitleSearch(List.of(), 2027);
        ImdbNameSearch.Outcome o = search.searchTitle("inception 2010");
        assertEquals(ImdbNameSearch.Status.FOUND, o.status());
        assertEquals("tt1375666", o.imdbId());
        assertEquals("www.omdbapi.com", f.uris.get(0).getHost());
        assertTrue(f.uris.get(0).getRawQuery().contains("s=inception"), f.uris.get(0).getRawQuery());
    }

    @Test
    void detailFetchesCountAgainstTheRateLimitButCacheHitsDoNot() throws Exception {
        FakeFetcher f = new FakeFetcher(INCEPTION);
        AtomicLong clock = new AtomicLong();
        OmdbDetails d = limited(f, clock, 1);
        assertNotNull(d.lookup("tt1375666").details());
        // cached: no request, no token
        assertNotNull(d.lookup("tt1375666").details());
        OmdbDetails.Result limited = d.lookup("tt0133093");
        assertTrue(limited.rateLimited());
        assertNull(limited.details());
        assertEquals(1, f.uris.size());
        // the limited miss was not cached: once the minute is over the id is fetched
        clock.addAndGet(60_000);
        f.body = MATRIX;
        OmdbDetails.Result retry = d.lookup("tt0133093");
        assertFalse(retry.rateLimited());
        assertNotNull(retry.details());
        assertEquals(2, f.uris.size());
    }

    @Test
    void titleSearchAndDetailsShareTheBudget() throws Exception {
        FakeFetcher f = new FakeFetcher("""
                {"Search":[{"Title":"Inception","Year":"2010","imdbID":"tt1375666","Type":"movie"}],
                 "totalResults":"1","Response":"True"}
                """);
        OmdbDetails d = limited(f, new AtomicLong(), 1);
        ImdbNameSearch search = d.createTitleSearch(List.of(), 2027);
        assertEquals(ImdbNameSearch.Status.FOUND, search.searchTitle("inception 2010").status());
        assertTrue(d.lookup("tt1375666").rateLimited());
        assertEquals(1, f.uris.size());
    }

    private static OmdbDetails limited(HttpFetcher fetcher, AtomicLong clock, int perMinute) throws Exception {
        OmdbDetails d = details(fetcher, clock);
        java.lang.reflect.Field limiter = OmdbDetails.class.getDeclaredField("_limiter");
        limiter.setAccessible(true);
        limiter.set(d, new SearchRateLimiter(perMinute, clock::get));
        return d;
    }
}
