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

import org.drftpd.tvmaze.master.metadata.TvEpisode;
import org.drftpd.tvmaze.master.metadata.TvMazeInfo;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.drftpd.master.vfs.PluginJsonCompat.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * TVMaze metadata in VFS files written by DrFTPD 4.x (json-compat fixtures).
 */
public class TvMazeJsonCompatTest {

    @BeforeAll
    static void setUp() throws Exception {
        setUpVfs();
    }

    @AfterAll
    static void tearDown() throws Exception {
        tearDownVfs();
    }

    @Test
    public void tvmaze() throws Exception {
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) read("/generated/Compat.Show.S01E02.720p-GRP");
        TvMazeInfo ti = (TvMazeInfo) dir.getPluginMap().get(TvMazeInfo.TVMAZEINFO);
        assertEquals(82, ti.getID());
        assertEquals("https://www.tvmaze.com/shows/82", ti.getURL());
        assertEquals("Compat Show", ti.getName());
        assertEquals("Scripted", ti.getType());
        assertArrayEquals(new String[]{"Drama", "Fantasy"}, ti.getGenres());
        assertEquals("Ended", ti.getStatus());
        assertEquals(60, ti.getRuntime());
        assertEquals("2011-04-17", ti.getPremiered());
        assertEquals("HBO", ti.getNetwork());
        assertEquals("<p>Summary</p>", ti.getSummary());
        TvEpisode prev = ti.getPreviousEP();
        assertEquals(4952, prev.getID());
        assertEquals("Pilot", prev.getName());
        assertEquals(1, prev.getSeason());
        assertEquals(1, prev.getNumber());
        assertEquals("2011-04-17", prev.getAirDate());
        TvEpisode next = ti.getNextEP();
        assertEquals(4953, next.getID());
        assertEquals("Second", next.getName());
        assertEquals(2, next.getNumber());
        // written once and referenced (@ref) from the episode list
        assertEquals(1, ti.getEPList().length);
        assertSame(next, ti.getEPList()[0]);
        roundTrip(dir);
    }
}
