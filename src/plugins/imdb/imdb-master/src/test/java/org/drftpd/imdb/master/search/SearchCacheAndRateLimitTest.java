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
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SearchCacheAndRateLimitTest {
    private final AtomicLong now = new AtomicLong(1_000_000L);

    @Test
    void cacheKeysOnNormalisedTitleAndYear() {
        SearchCache cache = new SearchCache(10_000, 1_000, now::get);
        cache.putHit(new ParsedRelease("The Matrix", 1999, "A"), "tt0133093", 100);
        SearchCache.Lookup l = cache.get(new ParsedRelease("matrix", 1999, "B"));
        assertEquals(SearchCache.State.HIT, l.state());
        assertEquals("tt0133093", l.imdbId());
        assertEquals(SearchCache.State.UNKNOWN, cache.get(new ParsedRelease("The Matrix", 2000, null)).state());
    }

    @Test
    void hitsAndMissesExpire() {
        SearchCache cache = new SearchCache(10_000, 1_000, now::get);
        ParsedRelease hit = new ParsedRelease("A", 2000, null);
        ParsedRelease miss = new ParsedRelease("B", 2000, null);
        cache.putHit(hit, "tt0000001", 100);
        cache.putMiss(miss);
        assertEquals(SearchCache.State.MISS, cache.get(miss).state());
        now.addAndGet(1_000);
        assertEquals(SearchCache.State.UNKNOWN, cache.get(miss).state());
        assertEquals(SearchCache.State.HIT, cache.get(hit).state());
        now.addAndGet(9_000);
        assertEquals(SearchCache.State.UNKNOWN, cache.get(hit).state());
    }

    @Test
    void zeroLifetimeDisablesCaching() {
        SearchCache cache = new SearchCache(0, 0, now::get);
        cache.putHit(new ParsedRelease("A", 2000, null), "tt0000001", 100);
        assertEquals(0, cache.size());
    }

    @Test
    void cacheIsBounded() {
        SearchCache cache = new SearchCache(10_000, 1_000, now::get);
        for (int i = 0; i < SearchCache.MAX_ENTRIES + 50; i++) {
            cache.putMiss(new ParsedRelease("T" + i, 2000, null));
        }
        assertEquals(SearchCache.MAX_ENTRIES, cache.size());
    }

    @Test
    void stringKeyedValuesAndMissesExpireAndAreBounded() {
        SearchCache cache = new SearchCache(10_000, 1_000, now::get);
        cache.putValue("tt1", "details");
        cache.putMiss("tt2");
        assertEquals(SearchCache.State.HIT, cache.get("tt1").state());
        assertEquals("details", cache.get("tt1").value());
        assertEquals(SearchCache.State.MISS, cache.get("tt2").state());
        assertEquals(SearchCache.State.UNKNOWN, cache.get("tt3").state());
        now.addAndGet(1_000);
        assertEquals(SearchCache.State.UNKNOWN, cache.get("tt2").state());
        assertEquals(SearchCache.State.HIT, cache.get("tt1").state());
        for (int i = 0; i < SearchCache.MAX_ENTRIES + 50; i++) {
            cache.putMiss("k" + i);
        }
        assertEquals(SearchCache.MAX_ENTRIES, cache.size());
        assertEquals(0, new SearchCache(0, 0, now::get).size());
    }

    @Test
    void rateLimiterSlidesOverOneMinute() {
        SearchRateLimiter limiter = new SearchRateLimiter(2, now::get);
        assertTrue(limiter.tryAcquire());
        now.addAndGet(10_000);
        assertTrue(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire());
        now.addAndGet(50_000);
        assertTrue(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire());
    }

    @Test
    void searchUsesCacheAndRateLimit() {
        AtomicInteger calls = new AtomicInteger();
        ImdbSearchSource source = new ImdbSearchSource() {
            public String name() {
                return "fake";
            }

            public String host() {
                return "fake.invalid";
            }

            public List<Candidate> search(String title, Integer year) {
                calls.incrementAndGet();
                return List.of(new Candidate("tt0133093", "The Matrix", 1999, Candidate.MOVIE));
            }
        };
        ImdbNameSearch search = new ImdbNameSearch(new ReleaseNameParser(List.of(), List.of(), 2027),
                new MatchScorer(90, true, false), source, new SearchCache(60_000, 60_000, now::get),
                new SearchRateLimiter(1, now::get));
        assertEquals(ImdbNameSearch.Status.FOUND, search.search("The.Matrix.1999.720p.BluRay.x264-A").status());
        // Other resolution, same movie: from the cache, the rate limit does not matter
        assertEquals(ImdbNameSearch.Status.FOUND, search.search("The.Matrix.1999.2160p.UHD.BluRay.x265-B").status());
        assertEquals(1, calls.get());
        // A new movie within the same minute stays queued
        assertEquals(ImdbNameSearch.Status.RATE_LIMITED, search.search("Inception.2010.1080p.BluRay.x264-C").status());
        assertEquals(1, calls.get());
        now.addAndGet(60_000);
        assertEquals(ImdbNameSearch.Status.NOT_FOUND, search.search("Inception.2010.1080p.BluRay.x264-C").status());
        assertEquals(2, calls.get());
        assertEquals(ImdbNameSearch.Status.SKIPPED, search.search("Show.S01E01.720p.HDTV.x264-D").status());
    }

    @Test
    void failedSearchIsCachedAsMiss() {
        AtomicInteger calls = new AtomicInteger();
        ImdbSearchSource failing = new ImdbSearchSource() {
            public String name() {
                return "fake";
            }

            public String host() {
                return "fake.invalid";
            }

            public List<Candidate> search(String title, Integer year) throws IOException {
                calls.incrementAndGet();
                throw new IOException("fake.invalid: HTTP 503");
            }
        };
        ImdbNameSearch search = new ImdbNameSearch(new ReleaseNameParser(List.of(), List.of(), 2027),
                new MatchScorer(90, true, false), failing, new SearchCache(60_000, 60_000, now::get),
                new SearchRateLimiter(10, now::get));
        assertEquals(ImdbNameSearch.Status.NOT_FOUND, search.search("Inception.2010.1080p.BluRay.x264-C").status());
        assertEquals(ImdbNameSearch.Status.NOT_FOUND, search.search("Inception.2010.720p.BluRay.x264-D").status());
        assertEquals(1, calls.get());
    }
}
