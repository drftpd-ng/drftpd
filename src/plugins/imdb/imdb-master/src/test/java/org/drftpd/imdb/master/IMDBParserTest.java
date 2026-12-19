/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */
package org.drftpd.imdb.master;

import org.drftpd.imdb.common.IMDBInfo;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IMDBParserTest {
    @Test
    void busyOmdbIsNotAMissAndIsReported() {
        OmdbDetails busy = new OmdbDetails(OmdbDetailsTest.KEY, uri -> OmdbDetailsTest.INCEPTION,
                new AtomicLong()::get, 0);
        IMDBParser nfo = new IMDBParser();
        nfo.doNFO("https://www.imdb.com/title/tt1375666/", busy, "https://imdb.com");
        assertFalse(nfo.foundMovie());
        assertTrue(nfo.isBusy());
        IMDBParser search = new IMDBParser();
        search.doSEARCH("inception", busy, "https://imdb.com");
        assertFalse(search.foundMovie());
        assertTrue(search.isBusy());
        // an ordinary miss is not busy
        IMDBParser miss = new IMDBParser();
        miss.doSEARCH("no+such+movie", OmdbDetailsTest.details(uri -> OmdbDetailsTest.NOT_FOUND), "https://imdb.com");
        assertFalse(miss.foundMovie());
        assertFalse(miss.isBusy());
    }

    @Test
    void titleUrlUsesConfiguredBase() {
        assertEquals("https://mirror.example/title/tt0133093",
                IMDBParser.toTitleUrl("https://mirror.example", "https://imdb.com/title/tt0133093"));
    }

    @Test
    void titleUrlAcceptsRelativePath() {
        assertEquals("https://imdb.com/title/tt0133093",
                IMDBParser.toTitleUrl("https://imdb.com", "/title/tt0133093"));
    }

    @Test
    void titleUrlPassesThroughOtherInput() {
        assertNull(IMDBParser.toTitleUrl("https://imdb.com", null));
        assertEquals("N|A", IMDBParser.toTitleUrl("https://imdb.com", "N|A"));
    }

    @Test
    void titleUrlHasSingleSlashWithTrailingSlashesInBase() {
        assertEquals("https://imdb.com/title/tt0133093",
                IMDBParser.toTitleUrl("https://imdb.com/", "/title/tt0133093"));
        assertEquals("https://imdb.com/title/tt0133093",
                IMDBParser.toTitleUrl("https://imdb.com///", "https://imdb.com/title/tt0133093"));
    }

    @Test
    void titleUrlHasSingleSlashWithoutTrailingSlashInBase() {
        assertEquals("https://imdb.com/title/tt0133093",
                IMDBParser.toTitleUrl("https://imdb.com", "title/tt0133093"));
    }

    @Test
    void nfoLinkWithOmdbKeyUsesOmdbAndKeepsTheReplyFormat() {
        List<URI> uris = new ArrayList<>();
        OmdbDetails omdb = OmdbDetailsTest.details(uri -> {
            uris.add(uri);
            return OmdbDetailsTest.INCEPTION;
        });
        IMDBParser parser = new IMDBParser();
        parser.doNFO("https://www.imdb.com/title/tt1375666/", omdb, "https://imdb.com");
        assertTrue(parser.foundMovie());
        assertEquals(1, uris.size());
        assertEquals("www.omdbapi.com", uris.get(0).getHost());
        Map<String, Object> env = parser.getEnv();
        assertEquals("Inception", env.get("title"));
        assertEquals(2010, env.get("year"));
        assertEquals("8.8", env.get("rating"));
        assertEquals(2345678, env.get("votes"));
        assertEquals(148, env.get("runtime"));
        assertEquals("Action|Adventure|Sci-Fi", env.get("genres"));
        assertEquals("English|Japanese|French", env.get("language"));
        assertEquals("United States|United Kingdom", env.get("country"));
        assertEquals("Christopher Nolan", env.get("director"));
        assertEquals("https://imdb.com/title/tt1375666", env.get("url"));

        IMDBInfo info = new IMDBInfo();
        IMDBUtils.setInfo(info, parser);
        assertTrue(info.getMovieFound());
        assertEquals(88, info.getRating());
        assertEquals(2345678, info.getVotes());

        // the same id again (another release of the movie) is served from the cache
        new IMDBParser().doNFO("/title/tt1375666", omdb, "https://imdb.com");
        assertEquals(1, uris.size());
    }

    @Test
    void nfoLinkWithOmdbKeyAndSeriesOrNoIdIsNotFound() {
        List<URI> uris = new ArrayList<>();
        OmdbDetails omdb = OmdbDetailsTest.details(uri -> {
            uris.add(uri);
            return OmdbDetailsTest.INCEPTION.replace("\"movie\"", "\"series\"");
        });
        IMDBParser parser = new IMDBParser();
        parser.doNFO("https://www.imdb.com/title/tt0903747/", omdb, "https://imdb.com");
        assertFalse(parser.foundMovie());
        assertEquals("N|A", parser.getEnv().get("title"));
        assertEquals("0", parser.getEnv().get("rating"));

        IMDBParser noId = new IMDBParser();
        noId.doNFO("https://www.imdb.com/name/nm0634240/", omdb, "https://imdb.com");
        assertFalse(noId.foundMovie());
        assertEquals(1, uris.size(), "no request without a title id");
    }

    @Test
    void siteImdbSearchesOmdbThenReadsTheDetails() {
        List<URI> uris = new ArrayList<>();
        OmdbDetails omdb = OmdbDetailsTest.details(uri -> {
            uris.add(uri);
            if (uri.getRawQuery().contains("&s=")) {
                return """
                        {"Search":[{"Title":"Inception: The Cobol Job","Year":"2010","imdbID":"tt5295894","Type":"movie"},
                         {"Title":"Inception","Year":"2010","imdbID":"tt1375666","Type":"movie"}],"Response":"True"}
                        """;
            }
            return OmdbDetailsTest.INCEPTION;
        }, new AtomicLong());
        IMDBParser parser = new IMDBParser();
        // as IMDBUtils.filterTitle leaves it: lower case and URL-encoded
        parser.doSEARCH("inception+2010", omdb, "https://imdb.com");
        assertTrue(parser.foundMovie());
        assertEquals(2, uris.size());
        assertTrue(uris.get(0).getRawQuery().endsWith("&s=inception&type=movie&y=2010"), uris.get(0).toString());
        assertTrue(uris.get(1).getRawQuery().contains("&i=tt1375666&"), uris.get(1).toString());
        Map<String, Object> env = parser.getEnv();
        assertEquals("Inception", env.get("title"));
        assertEquals("https://imdb.com/title/tt1375666", env.get("url"));
        assertEquals("inception+2010", env.get("searchstr"));
    }

    @Test
    void siteImdbSearchNotFound() {
        OmdbDetails omdb = OmdbDetailsTest.details(uri -> OmdbDetailsTest.NOT_FOUND);
        IMDBParser parser = new IMDBParser();
        parser.doSEARCH("no+such+movie", omdb, "https://imdb.com");
        assertFalse(parser.foundMovie());
        assertEquals("no+such+movie", parser.getEnv().get("searchstr"));
    }

    @Test
    void blockedAnswersAreDetected() {
        assertTrue(IMDBParser.isBlocked(202, null));
        assertTrue(IMDBParser.isBlocked(202, "<html>"));
        assertTrue(IMDBParser.isBlocked(403, null));
        assertTrue(IMDBParser.isBlocked(429, null));
        assertTrue(IMDBParser.isBlocked(200, ""));
        assertTrue(IMDBParser.isBlocked(200, "  \n"));
        assertFalse(IMDBParser.isBlocked(200, "<html>...</html>"));
        assertFalse(IMDBParser.isBlocked(404, null));
        assertFalse(IMDBParser.isBlocked(500, null));
    }

    @Test
    void blockedWarningIsOncePerReload() {
        OncePerReload once = new OncePerReload();
        assertTrue(once.first());
        assertFalse(once.first());
        assertFalse(once.first());
        once.reset();
        assertTrue(once.first());
        assertFalse(once.first());
    }

    @Test
    void imdbIdFromTitleUrl() {
        assertEquals("tt0133093", IMDBParser.imdbId("https://imdb.com/title/tt0133093/reference"));
        assertEquals("tt0133093", IMDBParser.imdbId("/title/tt0133093"));
        assertNull(IMDBParser.imdbId("https://imdb.com/name/nm0634240/"));
        assertNull(IMDBParser.imdbId(null));
    }
}
