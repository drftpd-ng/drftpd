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
import org.drftpd.imdb.master.search.ReleaseNameParser;
import org.drftpd.imdb.master.search.SearchCache;
import org.drftpd.imdb.master.search.SearchRateLimiter;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}
