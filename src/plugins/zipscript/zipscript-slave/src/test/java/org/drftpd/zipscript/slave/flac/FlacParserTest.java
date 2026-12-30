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
package org.drftpd.zipscript.slave.flac;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class FlacParserTest {

    @Test
    public void trackIsTheLeadingNumber() {
        assertEquals(1, FlacParser.parseTrack("1"));
        assertEquals(7, FlacParser.parseTrack("07"));
        assertEquals(1, FlacParser.parseTrack("1/12"));
        assertEquals(3, FlacParser.parseTrack(" 3 of 9"));
    }

    @Test
    public void anythingElseIsNoTrack() {
        for (String track : new String[]{"", " ", "A1", "/12", "-1", "99999999999999999999", "\u0661"}) {
            assertEquals(0, FlacParser.parseTrack(track), track);
        }
    }
}
