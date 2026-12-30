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
package org.drftpd.master.commands.list;

import org.drftpd.common.slave.LightRemoteInode;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A name goes back to the client with the bytes it was typed with, see {@link ListHandler#encode(String, boolean)}.
 */
class ListEncodingTest {

    /** What the control connection makes of the bytes a client sends */
    private static String typed(byte[] name) {
        return new String(name, StandardCharsets.ISO_8859_1);
    }

    @Test
    void namesKeepTheBytesOfTheClient() {
        byte[] utf8 = "Caf\u00e9 \u5343".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(utf8, ListHandler.encode(typed(utf8), true));
        byte[] latin1 = "Caf\u00e9".getBytes(StandardCharsets.ISO_8859_1);
        assertArrayEquals(latin1, ListHandler.encode(typed(latin1), true));
    }

    @Test
    void otherTextIsWrittenAsBefore() {
        assertArrayEquals("Caf\u00e9".getBytes(Charset.defaultCharset()), ListHandler.encode("Caf\u00e9", false));
        assertArrayEquals("\u5343".getBytes(Charset.defaultCharset()), ListHandler.encode("\u5343", true));
    }

    @Test
    void factsOfEveryGivenEntry() {
        String facts = ListHandler.toMLST(List.of(new LightRemoteInode("a.rar", "bob", "friends", 0L, 5L),
                new LightRemoteInode("CD1", "bob", "friends", true, 0L, 7L)));
        String[] lines = facts.split("\r\n");
        assertEquals(2, lines.length);
        assertTrue(lines[0].startsWith("type=file;size=5;") && lines[0].endsWith(" a.rar"), lines[0]);
        assertTrue(lines[1].startsWith("type=dir;size=7;") && lines[1].endsWith(" CD1"), lines[1]);
    }
}
