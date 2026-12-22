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
package org.drftpd.master.vfs;

import org.drftpd.imdb.common.IMDBInfo;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.drftpd.master.vfs.PluginJsonCompat.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * IMDB metadata in VFS files written by DrFTPD 4.x (json-compat fixtures).
 */
public class ImdbJsonCompatTest {

    @BeforeAll
    static void setUp() throws Exception {
        setUpVfs();
    }

    @AfterAll
    static void tearDown() throws Exception {
        tearDownVfs();
    }

    @Test
    public void imdb() throws Exception {
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) read("/generated/Compat.Movie.2001-GRP");
        IMDBInfo ii = (IMDBInfo) dir.getPluginMap().get(IMDBInfo.IMDBINFO);
        assertEquals("compat.nfo", ii.getNFOFileName());
        assertEquals("https://www.imdb.com/title/tt0000001/", ii.getURL());
        assertEquals(0x2F0L, ii.getChecksum());
        assertEquals("Compat Movie", ii.getTitle());
        assertTyped(2001, ii.getYear());
        assertEquals("English", ii.getLanguage());
        assertEquals("USA", ii.getCountry());
        assertEquals("Some Director", ii.getDirector());
        assertEquals("Drama, Sci-Fi", ii.getGenres());
        assertEquals("A plot with \"quotes\" and \u00fcmlauts.", ii.getPlot());
        assertTyped(78, ii.getRating());
        assertTyped(123456, ii.getVotes());
        assertTyped(142, ii.getRuntime());
        assertTrue(ii.getMovieFound());
        roundTrip(dir);
        roundTrip(read("/generated/Compat.Movie.2001-GRP/compat.nfo"));
    }
}
