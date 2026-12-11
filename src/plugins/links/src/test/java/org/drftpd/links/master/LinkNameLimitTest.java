/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License as published by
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
package org.drftpd.links.master;

import org.drftpd.links.master.types.nosample.NoSample;
import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class LinkNameLimitTest {

    private static NoSample nosample() {
        Properties p = new Properties();
        p.setProperty("1.linkname", "(no-sample)-${dirname}");
        return new NoSample(p, 1, "nosample");
    }

    private static String linkNameFor(String dirName) {
        return "(no-sample)-" + dirName;
    }

    @Test
    public void limitIsTheFileNameLimit() {
        assertEquals(255, LinkType.MAX_NAME_BYTES);
    }

    @Test
    public void nameOfExactlyTheLimitIsAccepted() {
        assertFalse(LinkType.exceedsNameLimit("a".repeat(255)));
        assertTrue(LinkType.exceedsNameLimit("a".repeat(256)));
    }

    @Test
    public void limitIsCountedInUtf8BytesNotChars() {
        // 128 chars, 256 bytes
        String name = "\u00e9".repeat(128);
        assertEquals(128, name.length());
        assertTrue(LinkType.exceedsNameLimit(name));
        assertFalse(LinkType.exceedsNameLimit("\u00e9".repeat(127)));
    }

    @Test
    public void defaultNoSampleLinkOfANearLimitReleaseIsRefused() {
        NoSample type = nosample();
        // "(no-sample)-" is 12 chars: a 243 char dir fits exactly, a 244 char one does not
        assertTrue(type.checkNameLength(linkNameFor("a".repeat(243)), "/MOVIES/" + "a".repeat(243)));
        String longDir = "a".repeat(244);
        assertFalse(type.checkNameLength(linkNameFor(longDir), "/MOVIES/" + longDir));
        // a repeated event for the same dir is refused again (the WARN is only logged once)
        assertFalse(type.checkNameLength(linkNameFor(longDir), "/MOVIES/" + longDir));
    }
}
