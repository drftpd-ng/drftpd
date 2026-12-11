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

import org.drftpd.imdb.common.IMDBInfo;
import org.drftpd.master.io.JsonData;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static java.nio.charset.StandardCharsets.UTF_8;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IMDBSourcePrecedenceTest {

    private static IMDBInfo searchResult(String id) {
        IMDBInfo info = new IMDBInfo();
        info.setURL("https://imdb.com/title/" + id);
        info.setSource(IMDBInfo.SOURCE_SEARCH);
        info.setScore(100);
        info.setTitle("Searched Title");
        info.setYear(1999);
        info.setGenres("Action");
        info.setRating(87);
        info.setMovieFound(true);
        return info;
    }

    private static IMDBInfo fromNfo(String id) {
        IMDBInfo info = new IMDBInfo();
        info.setURL("https://imdb.com/title/" + id);
        info.setNFOFileName("release.nfo");
        info.setChecksum(42L);
        return info;
    }

    @Test
    void nfoWithOtherIdWinsAndNeedsDetails() {
        IMDBInfo nfo = fromNfo("tt0000002");
        IMDBInfo result = IMDBSourcePrecedence.nfoOverSearch(searchResult("tt0000001"), nfo, "/MOVIES/x");
        assertSame(nfo, result);
        assertEquals(IMDBInfo.SOURCE_NFO, result.getSource());
        assertFalse(result.isFromSearch());
        assertNull(result.getScore());
        assertEquals("tt0000002", result.getImdbId());
        // Details are fetched again for the NFO's id
        assertFalse(result.getMovieFound());
        assertEquals("release.nfo", result.getNFOFileName());
    }

    @Test
    void nfoWithSameIdKeepsDetails() {
        IMDBInfo result = IMDBSourcePrecedence.nfoOverSearch(searchResult("tt0000001"), fromNfo("tt0000001"), "/MOVIES/x");
        assertEquals(IMDBInfo.SOURCE_NFO, result.getSource());
        assertTrue(result.getMovieFound());
        assertEquals("Searched Title", result.getTitle());
        assertEquals(87, result.getRating());
        assertEquals(42L, result.getChecksum());
        // The score stays: the NFO announce then knows the movie was announced on MKD
        assertEquals(100, result.getScore());
        assertFalse(IMDBPrintThread.announceable(result, false));
    }

    @Test
    void nfoWithOtherIdIsAnnounced() {
        IMDBInfo result = IMDBSourcePrecedence.nfoOverSearch(searchResult("tt0000001"), fromNfo("tt0000002"), "/MOVIES/x");
        assertTrue(IMDBPrintThread.announceable(result, false));
    }

    @Test
    void storedObjectsWithoutSourceReadAsNfo() {
        // As written by 4.x: no _source and no _score
        String old = "{\"@type\":\"org.drftpd.imdb.common.IMDBInfo\",\"_nfoFileName\":\"a.nfo\","
                + "\"_nfoURL\":\"https://imdb.com/title/tt0133093\",\"_checksum\":1,\"_title\":\"The Matrix\","
                + "\"_year\":1999,\"_foundMovie\":true}";
        IMDBInfo info = JsonData.read(new ByteArrayInputStream(old.getBytes(UTF_8)), IMDBInfo.class);
        assertEquals(IMDBInfo.SOURCE_NFO, info.getSource());
        assertFalse(info.isFromSearch());
        assertNull(info.getScore());
        assertEquals("tt0133093", info.getImdbId());
    }

    @Test
    void sourceSurvivesStorage() throws IOException {
        ByteArrayOutputStream json = new ByteArrayOutputStream();
        JsonData.write(json, searchResult("tt0000001"));
        IMDBInfo info = JsonData.read(new ByteArrayInputStream(json.toByteArray()), IMDBInfo.class);
        assertTrue(info.isFromSearch());
        assertEquals(100, info.getScore());
    }
}
