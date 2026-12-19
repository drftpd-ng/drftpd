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
package org.drftpd.common.protocol;

import org.junit.jupiter.api.Test;

import java.io.*;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The handshake object must stay readable between old and new slaves and masters.
 */
public class HandshakeWrapperTest {

    /**
     * A HandshakeWrapper(pluginStatus=true) written by a slave built before the version fields
     * were added (a 5.0 build from before this change).
     */
    private static final String OLD_SLAVE_HANDSHAKE =
            "rO0ABXNyACtvcmcuZHJmdHBkLmNvbW1vbi5wcm90b2NvbC5IYW5kc2hha2VXcmFwcGVyD7kHyZmDIHMCAAJaAAdfc3RhdHVzTAAKX2V4Y2VwdGlvbnQAFUxqYXZhL2xhbmcvRXhjZXB0aW9uO3hwAXA=";

    @Test
    public void serialVersionUidIsTheOneOfOlderBuilds() {
        // the value Java computed before the field was made explicit; changing it breaks mixed versions
        assertEquals(1132945343705718899L, ObjectStreamClass.lookup(HandshakeWrapper.class).getSerialVersionUID());
    }

    @Test
    public void aHandshakeFromAnOldSlaveIsReadWithoutVersions() throws Exception {
        byte[] bytes = Base64.getDecoder().decode(OLD_SLAVE_HANDSHAKE);
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
            HandshakeWrapper hw = (HandshakeWrapper) in.readObject();
            assertTrue(hw.pluginStatus());
            assertNull(hw.getDrftpdVersion());
            assertNull(hw.getDrftpdCommit());
            assertNull(hw.getJavaVersion());
        }
    }

    @Test
    public void oversizedVersionsAreCutWhileReading() throws Exception {
        HandshakeWrapper hw = new HandshakeWrapper();
        hw.setPluginStatus(true);
        hw.setVersions("5".repeat(100_000), "c".repeat(HandshakeWrapper.MAX_VERSION_LENGTH + 1), "25.0.1");

        HandshakeWrapper read = roundTrip(hw);
        assertTrue(read.pluginStatus());
        assertEquals("5".repeat(HandshakeWrapper.MAX_VERSION_LENGTH), read.getDrftpdVersion());
        assertEquals("c".repeat(HandshakeWrapper.MAX_VERSION_LENGTH), read.getDrftpdCommit());
        assertEquals("25.0.1", read.getJavaVersion());
    }

    @Test
    public void theCutDoesNotSplitASurrogatePair() {
        String before = "1".repeat(HandshakeWrapper.MAX_VERSION_LENGTH - 1);
        String cut = HandshakeWrapper.limit(before + "\uD83D\uDE00" + "tail");
        assertEquals(before, cut);
        assertFalse(Character.isHighSurrogate(cut.charAt(cut.length() - 1)));
        String exact = "1".repeat(HandshakeWrapper.MAX_VERSION_LENGTH);
        assertSame(exact, HandshakeWrapper.limit(exact));
        assertNull(HandshakeWrapper.limit(null));
    }

    private static HandshakeWrapper roundTrip(HandshakeWrapper hw) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bos)) {
            out.writeObject(hw);
        }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bos.toByteArray()))) {
            return (HandshakeWrapper) in.readObject();
        }
    }

    @Test
    public void versionsSurviveSerialization() throws Exception {
        HandshakeWrapper hw = new HandshakeWrapper();
        hw.setPluginStatus(true);
        hw.setVersions("5.0.0-SNAPSHOT", "abc1234", "25.0.1");

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bos)) {
            out.writeObject(hw);
        }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bos.toByteArray()))) {
            HandshakeWrapper read = (HandshakeWrapper) in.readObject();
            assertTrue(read.pluginStatus());
            assertEquals("5.0.0-SNAPSHOT", read.getDrftpdVersion());
            assertEquals("abc1234", read.getDrftpdCommit());
            assertEquals("25.0.1", read.getJavaVersion());
        }
    }
}
