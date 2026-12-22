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

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SearchConfigTest {
    /** Placeholder, not a real key */
    private static final String KEY = "placeholderKey42";

    private final List<String> warnings = new ArrayList<>();

    private SearchConfig parse(String... kv) {
        Properties p = new Properties();
        for (int i = 0; i < kv.length; i += 2) {
            p.setProperty(kv[i], kv[i + 1]);
        }
        return SearchConfig.parse(p, warnings::add);
    }

    private void assertNoKeyInWarnings() {
        for (String w : warnings) {
            assertFalse(w.contains(KEY), w);
        }
    }

    @Test
    void offByDefault() {
        SearchConfig c = parse();
        assertFalse(c.isEnabled());
        assertNull(c.createSource((u, h) -> ""));
        assertTrue(warnings.isEmpty());
        // Keys alone do not enable anything
        assertFalse(parse(SearchConfig.OMDB_KEY, KEY, SearchConfig.SOURCE, "suggest").isEnabled());
    }

    @Test
    void enabledWithoutSourceOrKeyStaysOff() {
        SearchConfig c = parse(SearchConfig.ENABLED, "true");
        assertFalse(c.isEnabled());
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("stays disabled"), warnings.get(0));
    }

    @Test
    void enabledWithoutSourcePicksADocumentedApiWithKey() {
        SearchConfig omdb = parse(SearchConfig.ENABLED, "true", SearchConfig.OMDB_KEY, KEY);
        assertTrue(omdb.isEnabled());
        assertInstanceOf(OmdbSource.class, omdb.createSource((u, h) -> ""));
        SearchConfig tmdb = parse(SearchConfig.ENABLED, "true", SearchConfig.TMDB_KEY, KEY);
        assertInstanceOf(TmdbSource.class, tmdb.createSource((u, h) -> ""));
        // Never the undocumented endpoint unless asked for
        assertFalse(parse(SearchConfig.ENABLED, "true").isEnabled());
    }

    @Test
    void explicitSources() {
        assertInstanceOf(SuggestSource.class,
                parse(SearchConfig.ENABLED, "true", SearchConfig.SOURCE, "suggest").createSource((u, h) -> ""));
        assertInstanceOf(TmdbSource.class, parse(SearchConfig.ENABLED, "true", SearchConfig.SOURCE, "TMDB",
                SearchConfig.TMDB_KEY, KEY, SearchConfig.OMDB_KEY, KEY).createSource((u, h) -> ""));
        assertFalse(parse(SearchConfig.ENABLED, "true", SearchConfig.SOURCE, "omdb").isEnabled());
        // A missing key logs exactly one warning: the one naming the key and saying the search stays disabled
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains(SearchConfig.OMDB_KEY), warnings.get(0));
        assertTrue(warnings.get(0).contains("stays disabled"), warnings.get(0));
        warnings.clear();
        assertFalse(parse(SearchConfig.ENABLED, "true", SearchConfig.SOURCE, "tmdb").isEnabled());
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains(SearchConfig.TMDB_KEY), warnings.get(0));
        assertTrue(warnings.get(0).contains("stays disabled"), warnings.get(0));
        warnings.clear();
        assertFalse(parse(SearchConfig.ENABLED, "true", SearchConfig.SOURCE, "tmdb", SearchConfig.OMDB_KEY, KEY).isEnabled());
        assertFalse(parse(SearchConfig.ENABLED, "true", SearchConfig.SOURCE, "google").isEnabled());
        assertNoKeyInWarnings();
    }

    @Test
    void defaults() {
        SearchConfig c = parse(SearchConfig.ENABLED, "true", SearchConfig.SOURCE, "suggest");
        assertEquals(90, c.getMinScore());
        assertFalse(c.acceptWithoutYear());
        assertFalse(c.allowTvMovie());
        assertEquals(30, c.getMaxPerMinute());
        assertEquals(7, c.getCacheDays());
        assertEquals(60, c.getFailedCacheMinutes());
        assertEquals(10, c.getTimeoutSeconds());
    }

    @Test
    void invalidValuesFailClosed() {
        String[][] bad = {
                {SearchConfig.ENABLED, "yes"},
                {SearchConfig.MIN_SCORE, "abc"},
                {SearchConfig.MIN_SCORE, "0"},
                {SearchConfig.MIN_SCORE, "101"},
                {SearchConfig.MAX_PER_MINUTE, "0"},
                {SearchConfig.CACHE_DAYS, "-1"},
                {SearchConfig.CACHE_FAILED_MINUTES, "x"},
                {SearchConfig.TIMEOUT, "120"},
                {SearchConfig.ACCEPT_WITHOUT_YEAR, "maybe"},
                {SearchConfig.TV_MOVIE, "1"},
                {"tag.1", "(unclosed"},
        };
        for (String[] kv : bad) {
            warnings.clear();
            Properties p = new Properties();
            p.setProperty(SearchConfig.ENABLED, "true");
            p.setProperty(SearchConfig.SOURCE, "suggest");
            p.setProperty(kv[0], kv[1]);
            assertFalse(SearchConfig.parse(p, warnings::add).isEnabled(), kv[0] + "=" + kv[1]);
            assertFalse(warnings.isEmpty(), kv[0]);
        }
    }

    @Test
    void keyWithUrlCharactersIsRefusedWithoutBeingLogged() {
        String evil = KEY + "&s=x";
        SearchConfig c = parse(SearchConfig.ENABLED, "true", SearchConfig.OMDB_KEY, evil);
        assertFalse(c.isEnabled());
        assertNoKeyInWarnings();
    }

    @Test
    void toStringHasNoKey() {
        SearchConfig c = parse(SearchConfig.ENABLED, "true", SearchConfig.OMDB_KEY, KEY);
        assertFalse(c.toString().contains(KEY));
        assertTrue(c.toString().contains("omdb"));
    }

    @Test
    void tagsAreCompiled() {
        SearchConfig c = parse(SearchConfig.ENABLED, "true", SearchConfig.SOURCE, "suggest", "tag.1", "mytag", "tag.2", "other");
        assertEquals(2, c.getTags().size());
        assertTrue(c.getTags().get(0).matcher("MYTAG").matches());
    }
}
