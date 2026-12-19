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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Free-text title search used by SITE IMDB / !imdb. No network: a fake source answers. */
class ImdbNameSearchTitleTest {
    /** Answers every query with the same hits and records what it was asked */
    static class FakeSource implements ImdbSearchSource {
        final List<String> titles = new ArrayList<>();
        final List<Integer> years = new ArrayList<>();
        final List<Candidate> hits;

        FakeSource(Candidate... hits) {
            this.hits = List.of(hits);
        }

        @Override
        public String name() {
            return "fake";
        }

        @Override
        public String host() {
            return "example.invalid";
        }

        @Override
        public List<Candidate> search(String title, Integer year) throws IOException {
            titles.add(title);
            years.add(year);
            return hits;
        }
    }

    private static final Candidate INCEPTION = new Candidate("tt1375666", "Inception", 2010, Candidate.MOVIE);
    private static final Candidate INCEPTION_TV = new Candidate("tt9999999", "Inception", 2010, Candidate.OTHER);

    private static ImdbNameSearch search(ImdbSearchSource source) {
        return new ImdbNameSearch(new ReleaseNameParser(List.of(), List.of(), 2027),
                new MatchScorer(90, false, false), source,
                new SearchCache(1000, 1000, () -> 0L), new SearchRateLimiter(10, () -> 0L));
    }

    @Test
    void titleWithYearResolvesId() {
        FakeSource source = new FakeSource(INCEPTION_TV, INCEPTION);
        ImdbNameSearch.Outcome o = search(source).searchTitle("inception 2010");
        assertEquals(ImdbNameSearch.Status.FOUND, o.status());
        assertEquals("tt1375666", o.imdbId());
        assertEquals(List.of("inception"), source.titles);
        assertEquals(List.of(2010), source.years);
    }

    @Test
    void titleWithoutYearTakesExactTitleEvenWithDefaultScorer() {
        FakeSource source = new FakeSource(INCEPTION);
        ImdbNameSearch.Outcome o = search(source).searchTitle("  Inception ");
        assertEquals(ImdbNameSearch.Status.FOUND, o.status());
        assertEquals("tt1375666", o.imdbId());
        assertNull(source.years.get(0));
    }

    @Test
    void titleWithoutYearRefusesOnlySimilarTitles() {
        FakeSource source = new FakeSource(new Candidate("tt0000001", "Inception of Evil", 2012, Candidate.MOVIE));
        assertEquals(ImdbNameSearch.Status.NOT_FOUND, search(source).searchTitle("inception").status());
    }

    @Test
    void wrongYearOrNoHitIsNotFound() {
        assertEquals(ImdbNameSearch.Status.NOT_FOUND,
                search(new FakeSource(INCEPTION)).searchTitle("inception 1999").status());
        assertEquals(ImdbNameSearch.Status.NOT_FOUND,
                search(new FakeSource()).searchTitle("no such movie").status());
    }

    @Test
    void sourceFailureIsNotFound() {
        ImdbSearchSource broken = new FakeSource() {
            @Override
            public List<Candidate> search(String title, Integer year) throws IOException {
                throw new IOException("example.invalid: HTTP 500");
            }
        };
        assertEquals(ImdbNameSearch.Status.NOT_FOUND, search(broken).searchTitle("inception 2010").status());
    }

    @Test
    void secondQueryIsServedFromCache() {
        FakeSource source = new FakeSource(INCEPTION);
        ImdbNameSearch s = search(source);
        s.searchTitle("inception 2010");
        assertEquals("tt1375666", s.searchTitle("Inception  2010").imdbId());
        assertEquals(1, source.titles.size());
    }

    @Test
    void rateLimitIsReported() {
        ImdbNameSearch s = new ImdbNameSearch(new ReleaseNameParser(), new MatchScorer(90, false, false),
                new FakeSource(INCEPTION), new SearchCache(1000, 1000, () -> 0L),
                new SearchRateLimiter(1, () -> 0L));
        assertEquals(ImdbNameSearch.Status.FOUND, s.searchTitle("inception 2010").status());
        assertEquals(ImdbNameSearch.Status.RATE_LIMITED, s.searchTitle("other 2011").status());
    }

    @Test
    void unusableQueriesAreSkipped() {
        ImdbNameSearch s = search(new FakeSource(INCEPTION));
        assertEquals(ImdbNameSearch.Status.SKIPPED, s.searchTitle("   ").status());
        assertEquals(ImdbNameSearch.Status.SKIPPED, s.searchTitle("???").status());
        // a lone number is the title, not a year
        assertEquals("2012", ImdbNameSearch.parseQuery("2012").orElseThrow().title());
        assertNull(ImdbNameSearch.parseQuery("2012").orElseThrow().year());
        assertEquals(2012, ImdbNameSearch.parseQuery("Blade Runner 2049 2012").orElseThrow().year());
    }

    @Test
    void queryIsUrlEncodedByTheSources() throws IOException {
        List<URI> uris = new ArrayList<>();
        HttpFetcher f = (uri, h) -> {
            uris.add(uri);
            return "{}";
        };
        try {
            new SuggestSource(f).search("a&b/../c?d#e", 2010);
        } catch (IOException ignored) {
            // the empty answer is not a valid response, only the request matters
        }
        try {
            new OmdbSource("KEY", f).search("a&b=c d", 2010);
        } catch (IOException ignored) {
        }
        assertEquals(2, uris.size());
        URI suggest = uris.get(0);
        assertTrue(suggest.getRawPath().startsWith("/suggestion/x/"));
        assertFalse(suggest.getRawPath().substring("/suggestion/x/".length()).contains("/"));
        assertNull(suggest.getRawFragment());
        String omdb = uris.get(1).getRawQuery();
        assertFalse(omdb.contains("a&b"), omdb);
        assertTrue(omdb.contains("a%26b%3Dc"), omdb);
    }

    @Test
    void withoutSearchConfigNoNameSearchIsBuilt() {
        // IMDBConfig builds no ImdbNameSearch then; without an OMDb key SITE IMDB answers notfound.nosearch
        SearchConfig c = SearchConfig.parse(new Properties(), msg -> { });
        assertFalse(c.isEnabled());
        assertNull(c.createSource((u, h) -> ""));
    }

    @Test
    void trailingNumberThatIsPartOfTheTitleIsSearchedAgainWithoutYear() {
        Candidate bladeRunner = new Candidate("tt1856101", "Blade Runner 2049", 2017, Candidate.MOVIE);
        // answers only the whole-text search
        FakeSource source = new FakeSource(bladeRunner) {
            @Override
            public List<Candidate> search(String title, Integer year) throws IOException {
                super.search(title, year);
                return title.equals("blade runner 2049") ? hits : List.of();
            }
        };
        ImdbNameSearch.Outcome o = search(source).searchTitle("blade runner 2049");
        assertEquals(ImdbNameSearch.Status.FOUND, o.status());
        assertEquals("tt1856101", o.imdbId());
        assertEquals(List.of("blade runner", "blade runner 2049"), source.titles);
        assertEquals(java.util.Arrays.asList(2049, null), source.years);
    }

    @Test
    void noSecondSearchWhenTheYearSearchFindsOrThereIsNoYear() {
        FakeSource found = new FakeSource(INCEPTION);
        assertEquals(ImdbNameSearch.Status.FOUND, search(found).searchTitle("inception 2010").status());
        assertEquals(1, found.titles.size());
        FakeSource none = new FakeSource();
        assertEquals(ImdbNameSearch.Status.NOT_FOUND, search(none).searchTitle("nothing here").status());
        assertEquals(1, none.titles.size());
    }

    @Test
    void secondSearchIsRateLimitedToo() {
        FakeSource none = new FakeSource();
        ImdbNameSearch s = new ImdbNameSearch(new ReleaseNameParser(List.of(), List.of(), 2027),
                new MatchScorer(90, false, false), none,
                new SearchCache(1000, 1000, () -> 0L), new SearchRateLimiter(1, () -> 0L));
        assertEquals(ImdbNameSearch.Status.RATE_LIMITED, s.searchTitle("blade runner 2049").status());
        assertEquals(1, none.titles.size());
    }
}
