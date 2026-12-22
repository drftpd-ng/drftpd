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
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Each source against fixed JSON answers (shaped like the documented responses); no network.
 */
class SearchSourcesTest {
    /** Placeholder, not a real key */
    private static final String KEY = "testkey123";

    static String fixture(String name) {
        try (InputStream in = SearchSourcesTest.class.getResourceAsStream("/imdb-search/" + name)) {
            if (in == null) {
                throw new IllegalStateException("missing fixture " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Answers by path, records every request */
    static final class FakeFetcher implements HttpFetcher {
        final Map<String, String> byPath = new HashMap<>();
        final List<URI> uris = new ArrayList<>();
        final List<Map<String, String>> headers = new ArrayList<>();

        FakeFetcher answer(String path, String fixture) {
            byPath.put(path, fixture(fixture));
            return this;
        }

        @Override
        public String get(URI uri, Map<String, String> h) throws IOException {
            uris.add(uri);
            headers.add(h);
            String body = byPath.get(uri.getPath());
            if (body == null) {
                throw new IOException(uri.getHost() + ": HTTP 404");
            }
            return body;
        }
    }

    @Test
    void omdbFindsMatrix() throws IOException {
        FakeFetcher f = new FakeFetcher().answer("/", "omdb-search-matrix.json");
        OmdbSource src = new OmdbSource(KEY, f);
        List<Candidate> c = src.search("The Matrix & Co", 1999);
        assertEquals(3, c.size());
        assertEquals(new Candidate("tt0133093", "The Matrix", 1999, Candidate.MOVIE), c.get(0));
        URI uri = f.uris.get(0);
        assertEquals("https", uri.getScheme());
        assertEquals(OmdbSource.HOST, uri.getHost());
        assertTrue(uri.getRawQuery().contains("s=The+Matrix+%26+Co"), uri.getRawQuery());
        assertTrue(uri.getRawQuery().contains("y=1999"));
        assertTrue(uri.getRawQuery().contains("type=movie"));
        assertEquals("tt0133093", src.resolveImdbId(c.get(0)));
    }

    @Test
    void omdbNotFoundIsEmpty() throws IOException {
        assertTrue(new OmdbSource(KEY, new FakeFetcher().answer("/", "omdb-not-found.json")).search("Nothing", null).isEmpty());
    }

    @Test
    void omdbErrorIsReportedWithoutKey() {
        IOException e = assertThrows(IOException.class,
                () -> new OmdbSource(KEY, new FakeFetcher().answer("/", "omdb-invalid-key.json")).search("X", 2000));
        assertTrue(e.getMessage().contains("Invalid API key"));
        assertFalse(e.getMessage().contains(KEY));
    }

    @Test
    void tmdbSearchesAndResolvesImdbId() throws IOException {
        FakeFetcher f = new FakeFetcher()
                .answer("/3/search/movie", "tmdb-search-matrix.json")
                .answer("/3/movie/603/external_ids", "tmdb-external-ids.json");
        TmdbSource src = new TmdbSource(KEY, f);
        List<Candidate> c = src.search("The Matrix", 1999);
        assertEquals(new Candidate("tmdb:603", "The Matrix", 1999, Candidate.MOVIE), c.get(0));
        // original_title differing from title gives a second candidate with the same id
        assertTrue(c.contains(new Candidate("tmdb:999999", "La Matrice", null, Candidate.MOVIE)));
        assertEquals("tt0133093", src.resolveImdbId(c.get(0)));
        assertEquals(TmdbSource.HOST, f.uris.get(0).getHost());
        assertTrue(f.uris.get(0).getRawQuery().contains("query=The+Matrix"));
        assertTrue(f.uris.get(0).getRawQuery().contains("api_key=" + KEY));
        assertTrue(f.headers.get(0).isEmpty());
    }

    @Test
    void tmdbBearerTokenGoesInHeader() throws IOException {
        String token = "eyJplaceholder.token.value";
        FakeFetcher f = new FakeFetcher().answer("/3/search/movie", "tmdb-search-matrix.json");
        new TmdbSource(token, f).search("The Matrix", null);
        assertFalse(f.uris.get(0).toString().contains(token));
        assertEquals("Bearer " + token, f.headers.get(0).get("Authorization"));
    }

    @Test
    void tmdbIgnoresForeignIds() throws IOException {
        assertNull(new TmdbSource(KEY, new FakeFetcher()).resolveImdbId(new Candidate("tt1", "X", 2000, Candidate.MOVIE)));
    }

    @Test
    void suggestMapsTypesAndSkipsNames() throws IOException {
        FakeFetcher f = new FakeFetcher().answer("/suggestion/x/the matrix 1999.json", "suggest-matrix.json");
        List<Candidate> c = new SuggestSource(f).search("The Matrix", 1999);
        assertEquals(3, c.size());
        assertEquals(new Candidate("tt0133093", "The Matrix", 1999, Candidate.MOVIE), c.get(0));
        assertEquals(Candidate.TV_MOVIE, c.get(1).type());
        assertEquals(Candidate.OTHER, c.get(2).type());
        URI uri = f.uris.get(0);
        assertEquals(SuggestSource.HOST, uri.getHost());
        assertEquals("/suggestion/x/the%20matrix%201999.json", uri.getRawPath());
    }

    @Test
    void suggestEncodesPathTraversal() {
        URI uri = new SuggestSource(new FakeFetcher()).searchUri("../../evil?x=1#y", null);
        assertEquals(SuggestSource.HOST, uri.getHost());
        assertTrue(uri.getRawPath().startsWith("/suggestion/x/"));
        assertNull(uri.getRawQuery());
        assertNull(uri.getRawFragment());
        assertFalse(uri.getRawPath().substring("/suggestion/x/".length()).contains("/"));
    }

    @Test
    void endToEndWithScoring() throws IOException {
        FakeFetcher f = new FakeFetcher().answer("/suggestion/x/the matrix 1999.json", "suggest-matrix.json");
        ImdbNameSearch search = new ImdbNameSearch(new ReleaseNameParser(List.of(), List.of(), 2027),
                new MatchScorer(90, true, false), new SuggestSource(f),
                new SearchCache(1000, 1000, () -> 0L), new SearchRateLimiter(10, () -> 0L));
        ImdbNameSearch.Outcome o = search.search("The.Matrix.1999.1080p.BluRay.x264-GRP");
        assertEquals(ImdbNameSearch.Status.FOUND, o.status());
        assertEquals("tt0133093", o.imdbId());
        assertEquals(100, o.score());
    }

    @Test
    void invalidJsonIsAnIOException() {
        HttpFetcher broken = (uri, h) -> "<html>blocked</html>";
        assertThrows(IOException.class, () -> new SuggestSource(broken).search("X", 2000));
        assertThrows(IOException.class, () -> new OmdbSource(KEY, broken).search("X", 2000));
    }

    @Test
    void jdkFetcherOnlyContactsAllowedHttpsHost() {
        JdkHttpFetcher fetcher = new JdkHttpFetcher(Duration.ofSeconds(1), Set.of(OmdbSource.HOST));
        IOException e = assertThrows(IOException.class,
                () -> fetcher.get(URI.create("https://evil.example/?apikey=" + KEY), Map.of()));
        assertFalse(e.getMessage().contains(KEY));
        assertThrows(IOException.class, () -> fetcher.get(URI.create("http://" + OmdbSource.HOST + "/"), Map.of()));
    }

    @Test
    void bodyIsCappedWhileReading() throws IOException {
        byte[] ok = new byte[100];
        assertEquals(100, JdkHttpFetcher.readCapped(new java.io.ByteArrayInputStream(ok), 100).length);
        // An endless body is refused once it passes the cap, without reading it all
        InputStream endless = new InputStream() {
            @Override
            public int read() {
                return 'x';
            }

            @Override
            public int read(byte[] b, int off, int len) {
                java.util.Arrays.fill(b, off, off + len, (byte) 'x');
                return len;
            }
        };
        assertThrows(IOException.class, () -> JdkHttpFetcher.readCapped(endless, JdkHttpFetcher.MAX_BODY));
    }
}
