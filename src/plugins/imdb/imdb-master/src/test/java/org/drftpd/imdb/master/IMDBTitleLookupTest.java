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

import org.drftpd.imdb.master.search.Candidate;
import org.drftpd.imdb.master.search.ImdbNameSearch;
import org.drftpd.imdb.master.search.ImdbSearchSource;
import org.drftpd.imdb.master.search.MatchScorer;
import org.drftpd.imdb.master.search.OmdbDetails;
import org.drftpd.imdb.master.search.ReleaseNameParser;
import org.drftpd.imdb.master.search.SearchCache;
import org.drftpd.imdb.master.search.SearchRateLimiter;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Properties;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The decision SITE IMDB makes from the title search outcome (no network, no FTP session) */
class IMDBTitleLookupTest {
    private static ImdbNameSearch search(List<Candidate> hits, int perMinute) {
        ImdbSearchSource source = new ImdbSearchSource() {
            public String name() {
                return "fake";
            }

            public String host() {
                return "example.invalid";
            }

            public List<Candidate> search(String title, Integer year) {
                return hits;
            }
        };
        return new ImdbNameSearch(new ReleaseNameParser(List.of(), List.of(), 2027),
                new MatchScorer(90, false, false), source,
                new SearchCache(1000, 1000, () -> 0L), new SearchRateLimiter(perMinute, () -> 0L));
    }

    @Test
    void noSearchSourceAnswersNosearch() {
        List<String> fetched = new ArrayList<>();
        assertEquals("notfound.nosearch", IMDB.lookupTitle(null, "inception", fetched::add));
        assertTrue(fetched.isEmpty());
    }

    @Test
    void rateLimitedAnswersBusy() {
        List<String> fetched = new ArrayList<>();
        assertEquals("notfound.busy", IMDB.lookupTitle(search(List.of(), 0), "inception", fetched::add));
        assertTrue(fetched.isEmpty());
    }

    @Test
    void foundFetchesTheDetails() {
        List<String> fetched = new ArrayList<>();
        ImdbNameSearch s = search(List.of(new Candidate("tt1375666", "Inception", 2010, Candidate.MOVIE)), 10);
        assertEquals("notfound", IMDB.lookupTitle(s, "inception 2010", fetched::add));
        assertEquals(List.of("/title/tt1375666"), fetched);
    }

    @Test
    void nothingFoundAnswersNotfound() {
        List<String> fetched = new ArrayList<>();
        assertEquals("notfound", IMDB.lookupTitle(search(List.of(), 10), "no such film", fetched::add));
        assertTrue(fetched.isEmpty());
    }

    private static final String INCEPTION = """
            {"Title":"Inception","Year":"2010","Runtime":"148 min","Genre":"Action",
             "Director":"Christopher Nolan","Plot":"A thief.","Language":"English","Country":"United States",
             "imdbRating":"8.8","imdbVotes":"2,345,678","imdbID":"tt1375666","Type":"movie","Response":"True"}
            """;

    private static OmdbDetails details(int perMinute, List<String> requests) {
        return new OmdbDetails("placeholderKey42", (uri, h) -> {
            requests.add(uri.getHost());
            return INCEPTION;
        }, 1000, 1000, () -> 0L, new SearchRateLimiter(perMinute, () -> 0L));
    }

    @Test
    void foundButDetailsRateLimitedAnswersBusy() {
        IMDBConfig.createForTesting(new Properties());
        List<String> requests = new ArrayList<>();
        IMDBParser imdb = new IMDBParser();
        ImdbNameSearch s = search(List.of(new Candidate("tt1375666", "Inception", 2010, Candidate.MOVIE)), 10);
        assertEquals("notfound.busy", IMDB.lookupTitleAndDetails(s, "inception 2010", imdb, details(0, requests)));
        assertTrue(imdb.rateLimited());
        assertTrue(requests.isEmpty());
    }

    @Test
    void foundAndDetailsFetchedIsNotBusy() {
        IMDBConfig.createForTesting(new Properties());
        List<String> requests = new ArrayList<>();
        IMDBParser imdb = new IMDBParser();
        ImdbNameSearch s = search(List.of(new Candidate("tt1375666", "Inception", 2010, Candidate.MOVIE)), 10);
        assertEquals("notfound", IMDB.lookupTitleAndDetails(s, "inception 2010", imdb, details(10, requests)));
        assertTrue(imdb.foundMovie());
        assertFalse(imdb.rateLimited());
        assertEquals(1, requests.size());
    }

    @Test
    void searchRateLimitedStillAnswersBusyWithoutDetails() {
        IMDBConfig.createForTesting(new Properties());
        List<String> requests = new ArrayList<>();
        IMDBParser imdb = new IMDBParser();
        assertEquals("notfound.busy", IMDB.lookupTitleAndDetails(search(List.of(), 0), "inception", imdb,
                details(10, requests)));
        assertFalse(imdb.rateLimited());
        assertTrue(requests.isEmpty());
    }

    private static ImdbSearchSource named(String name) {
        return new ImdbSearchSource() {
            public String name() {
                return name;
            }

            public String host() {
                return "example.invalid";
            }

            public List<Candidate> search(String title, Integer year) {
                return List.of(new Candidate("tt1375666", "Inception", 2010, Candidate.MOVIE));
            }
        };
    }

    @Test
    void omdbNameSearchAndDetailsShareOneBudget() {
        OmdbDetails omdb = details(3, new ArrayList<>());
        SearchRateLimiter shared = IMDBConfig.nameSearchLimiter(named("omdb"), omdb, 3);
        // the details' own limiter is the one the name search uses
        assertTrue(shared == omdb.limiter());
        // 3 a minute across both paths: 1 search + 2 detail fetches use it up
        assertTrue(shared.tryAcquire());
        assertFalse(omdb.lookup("tt1375666").rateLimited());
        assertFalse(omdb.lookup("tt0133093").rateLimited());
        assertFalse(shared.tryAcquire());
        assertTrue(omdb.lookup("tt0000002").rateLimited());
    }

    @Test
    void otherSourcesOrNoOmdbKeepTheirOwnBudget() {
        OmdbDetails omdb = details(1, new ArrayList<>());
        assertFalse(IMDBConfig.nameSearchLimiter(named("tmdb"), omdb, 1) == omdb.limiter());
        assertFalse(IMDBConfig.nameSearchLimiter(named("suggest"), omdb, 1) == omdb.limiter());
        SearchRateLimiter own = IMDBConfig.nameSearchLimiter(named("omdb"), null, 1);
        assertTrue(own.tryAcquire());
        assertFalse(own.tryAcquire());
    }
}
