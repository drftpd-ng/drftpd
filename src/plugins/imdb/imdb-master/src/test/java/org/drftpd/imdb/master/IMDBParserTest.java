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
import org.drftpd.imdb.master.search.OmdbDetails;
import org.drftpd.imdb.master.search.SearchRateLimiter;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IMDBParserTest {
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

    private static final String INCEPTION = """
            {"Title":"Inception","Year":"2010","Runtime":"148 min","Genre":"Action, Adventure, Sci-Fi",
             "Director":"Christopher Nolan","Plot":"A thief who steals corporate secrets.",
             "Language":"English, Japanese, French","Country":"United States, United Kingdom",
             "imdbRating":"8.8","imdbVotes":"2,345,678","imdbID":"tt1375666","Type":"movie","Response":"True"}
            """;

    @Test
    void nfoLinkWithOmdbKeyUsesOmdbAndKeepsTheReplyFormat() {
        IMDBConfig.createForTesting(new Properties());
        List<URI> uris = new ArrayList<>();
        OmdbDetails omdb = new OmdbDetails("placeholderKey42", (uri, h) -> {
            uris.add(uri);
            return INCEPTION;
        }, 1000, 1000, () -> 0L);
        IMDBParser parser = new IMDBParser();
        parser.doNFO("https://www.imdb.com/title/tt1375666/", omdb);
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
        assertEquals("https://imdb.com/title/tt1375666", env.get("url"));

        IMDBInfo info = new IMDBInfo();
        IMDBUtils.setInfo(info, parser);
        assertTrue(info.getMovieFound());
        assertEquals(88, info.getRating());
        assertEquals("Christopher Nolan", info.getDirector());

        // the same id again (another release of the movie) is served from the cache
        new IMDBParser().doNFO("/title/tt1375666", omdb);
        assertEquals(1, uris.size());
    }

    @Test
    void rateLimitedIsTrueOnlyWhenTheDetailsLookupWasLimited() {
        IMDBConfig.createForTesting(new Properties());
        List<URI> uris = new ArrayList<>();
        OmdbDetails limited = new OmdbDetails("placeholderKey42", (uri, h) -> {
            uris.add(uri);
            return INCEPTION;
        }, 1000, 1000, () -> 0L, new SearchRateLimiter(0, () -> 0L));
        IMDBParser parser = new IMDBParser();
        assertFalse(parser.rateLimited());
        parser.doNFO("/title/tt1375666", limited);
        assertTrue(parser.rateLimited());
        assertFalse(parser.foundMovie());
        assertTrue(uris.isEmpty());

        OmdbDetails open = new OmdbDetails("placeholderKey42", (uri, h) -> INCEPTION, 1000, 1000, () -> 0L,
                new SearchRateLimiter(5, () -> 0L));
        IMDBParser ok = new IMDBParser();
        ok.doNFO("/title/tt1375666", open);
        assertTrue(ok.foundMovie());
        assertFalse(ok.rateLimited());

        // an unknown id is not found, but it is not a rate limit either
        OmdbDetails unknown = new OmdbDetails("placeholderKey42",
                (uri, h) -> "{\"Response\":\"False\",\"Error\":\"Incorrect IMDb ID.\"}", 1000, 1000, () -> 0L,
                new SearchRateLimiter(5, () -> 0L));
        IMDBParser miss = new IMDBParser();
        miss.doNFO("/title/tt0000001", unknown);
        assertFalse(miss.foundMovie());
        assertFalse(miss.rateLimited());
    }

    @Test
    void nfoLinkWithOmdbKeyAndSeriesIsNotFound() {
        IMDBConfig.createForTesting(new Properties());
        OmdbDetails omdb = new OmdbDetails("placeholderKey42",
                (uri, h) -> INCEPTION.replace("\"movie\"", "\"series\""), 1000, 1000, () -> 0L);
        IMDBParser parser = new IMDBParser();
        parser.doNFO("/title/tt0903747", omdb);
        assertFalse(parser.foundMovie());
        assertEquals("N|A", parser.getTitle());
    }

    @Test
    void imdbIdIsTakenFromTheTitleUrl() {
        assertEquals("tt1375666", IMDBParser.imdbId("https://imdb.com/title/tt1375666"));
        assertNull(IMDBParser.imdbId("N|A"));
        assertNull(IMDBParser.imdbId(null));
    }

    @Test
    void botChallengeIsRecognised() {
        assertTrue(IMDBParser.isBlocked(202, null));
        assertTrue(IMDBParser.isBlocked(200, ""));
        assertTrue(IMDBParser.isBlocked(403, null));
        assertFalse(IMDBParser.isBlocked(200, "<html>"));
        assertFalse(IMDBParser.isBlocked(404, null));
    }

    @Test
    void scrapeBlockedWarningIsOncePerReload() {
        IMDBConfig config = IMDBConfig.createForTesting(new Properties());
        assertTrue(config.firstScrapeBlocked());
        assertFalse(config.firstScrapeBlocked());
        assertTrue(IMDBConfig.createForTesting(new Properties()).firstScrapeBlocked());
    }

    @Test
    void omdbKeyEnablesTitleSearchWithoutSearchEnabled() {
        IMDBConfig none = IMDBConfig.createForTesting(new Properties());
        assertNull(none.getOmdbDetails());
        assertNull(none.getTitleSearch());
        Properties p = new Properties();
        p.setProperty(OmdbDetails.KEY, "placeholderKey42");
        IMDBConfig withKey = IMDBConfig.createForTesting(p);
        assertNull(withKey.getNameSearch());
        assertTrue(withKey.getOmdbDetails() != null);
        assertTrue(withKey.getTitleSearch() != null);
    }
}
