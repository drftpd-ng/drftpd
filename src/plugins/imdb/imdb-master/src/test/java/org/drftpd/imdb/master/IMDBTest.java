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

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Which theme key SITE IMDB answers with when it finds no movie */
class IMDBTest {
    private static final String BASE = "https://imdb.com";

    @Test
    void withoutAKeyTheSearchIsNotConfigured() {
        IMDBParser parser = new IMDBParser();
        parser.setSearchString("inception");
        assertEquals("notfound.nosearch", IMDB.notFoundKey(false, parser));
    }

    @Test
    void busyOmdbAnswersBusy() {
        OmdbDetails busy = new OmdbDetails(OmdbDetailsTest.KEY, uri -> OmdbDetailsTest.INCEPTION,
                new AtomicLong()::get, 0);
        IMDBParser parser = new IMDBParser();
        parser.doSEARCH("inception", busy, BASE);
        assertEquals("notfound.busy", IMDB.notFoundKey(true, parser));
    }

    @Test
    void foundMovieHasNoNotFoundKey() {
        OmdbDetails omdb = OmdbDetailsTest.details(uri -> uri.getRawQuery().contains("&s=")
                ? "{\"Search\":[{\"Title\":\"Inception\",\"Type\":\"movie\",\"imdbID\":\"tt1375666\"}],"
                + "\"Response\":\"True\"}"
                : OmdbDetailsTest.INCEPTION);
        IMDBParser parser = new IMDBParser();
        parser.doSEARCH("inception", omdb, BASE);
        assertNull(IMDB.notFoundKey(true, parser));
    }

    @Test
    void unknownMovieAnswersNotFound() {
        IMDBParser parser = new IMDBParser();
        parser.doSEARCH("no+such+movie", OmdbDetailsTest.details(uri -> OmdbDetailsTest.NOT_FOUND), BASE);
        assertEquals("notfound", IMDB.notFoundKey(true, parser));
    }
}
