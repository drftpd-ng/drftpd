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
package org.drftpd.zipscript.master.files;

import org.drftpd.zipscript.master.files.RaceStatsText.Position;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class RaceStatsTextTest {

    @Test
    void usersGroupsAndTotal() {
        String[] lines = RaceStatsText.format("Some.Release-GRP",
                List.of(new Position("anna/ONE", 3, 3000000L, 2000000L), new Position("bob/TWO", 1, 1000000L, 500000L)),
                List.of(new Position("ONE", 3, 3000000L, 2000000L), new Position("TWO", 1, 1000000L, 500000L)),
                new Position("", 4, 4000000L, 1200000L)).split("\r\n");
        assertEquals("Race stats of Some.Release-GRP", lines[0]);
        assertTrue(lines[2].matches(" +# +Users +Files +Size +Speed +Share"), lines[2]);
        assertTrue(lines[3].matches(" +1 +anna/ONE +3 .* 75%"), lines[3]);
        assertTrue(lines[4].matches(" +2 +bob/TWO +1 .* 25%"), lines[4]);
        assertTrue(lines[6].matches(" +# +Groups .*"), lines[6]);
        assertTrue(lines[7].matches(" +1 +ONE +3 .* 75%"), lines[7]);
        assertTrue(lines[10].matches(" +Total +4 .* 100%"), lines[10]);
        assertEquals(lines[3].length(), lines[10].length());
    }

    @Test
    void fileNames() {
        assertTrue(ReleaseFileCreator.isValidStatsName("race-stats.txt"));
        assertTrue(ReleaseFileCreator.isValidStatsName(".message"));
        assertFalse(ReleaseFileCreator.isValidStatsName(""));
        assertFalse(ReleaseFileCreator.isValidStatsName(".."));
        assertFalse(ReleaseFileCreator.isValidStatsName("a/b.txt"));
        assertFalse(ReleaseFileCreator.isValidStatsName("stats.SFV"));
    }
}
