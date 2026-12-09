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
package org.drftpd.links.master;

import org.drftpd.links.master.types.sorted.Sorted;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

public class LinkManagerTest {

    private static Properties sorted(String sortby) {
        Properties p = new Properties();
        p.setProperty("3.type", "SORTED");
        p.setProperty("3.sortby", sortby);
        p.setProperty("3.dirname", "/MP3/SORTED/BY-GENRE");
        p.setProperty("3.section", "*");
        p.setProperty("3.linkname", "${dirname}");
        return p;
    }

    @Test
    void validSortedEntryIsLoaded() {
        LinkType link = LinkManager.newLinkType(Sorted.class, 3, "SORTED", sorted("genre"));
        assertNotNull(link);
        assertEquals("sorted", link.getEventType());
    }

    @Test
    void invalidSortedEntryIsSkipped() {
        assertNull(LinkManager.newLinkType(Sorted.class, 3, "SORTED", sorted("mood")));
    }

    @Test
    void missingLinknameIsStillSkipped() {
        Properties p = sorted("year");
        p.remove("3.linkname");
        assertNull(LinkManager.newLinkType(Sorted.class, 3, "SORTED", p));
    }

    @Test
    void secondSortedEntryOnTheSameDirIsSkipped() {
        Map<String, Integer> claimed = new HashMap<>();
        Properties genre = sorted("genre");
        genre.setProperty("3.dirname", "/SORTED/BY-GENRE");
        assertTrue(LinkManager.claimExclusiveDir(claimed, 3, LinkManager.newLinkType(Sorted.class, 3, "SORTED", genre)));
        Properties again = sorted("year");
        again.setProperty("3.dirname", "/sorted/by-genre/");
        assertFalse(LinkManager.claimExclusiveDir(claimed, 4, LinkManager.newLinkType(Sorted.class, 3, "SORTED", again)));
        Properties other = sorted("year");
        other.setProperty("3.dirname", "/SORTED/BY-YEAR");
        assertTrue(LinkManager.claimExclusiveDir(claimed, 5, LinkManager.newLinkType(Sorted.class, 3, "SORTED", other)));
    }
}
