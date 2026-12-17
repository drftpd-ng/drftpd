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
package org.drftpd.master.slavemanagement;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The versions a slave reports in its handshake, as the master keeps and shows them.
 */
public class RemoteSlaveVersionTest {

    @Test
    public void aSlaveThatSentNothingIsUnknown() {
        RemoteSlave rs = new RemoteSlave("old");
        assertEquals("unknown", rs.getReportedVersion());
        assertEquals("unknown", rs.getReportedJava());

        // what the master reads from a slave older than the version fields
        rs.setReportedVersions(null, null, null);
        assertEquals("unknown", rs.getReportedVersion());
        assertEquals("unknown", rs.getReportedJava());
    }

    @Test
    public void reportedVersionsAreKept() {
        RemoteSlave rs = new RemoteSlave("new");
        rs.setReportedVersions("5.0.0-SNAPSHOT", "abc1234", "25.0.1");
        assertEquals("5.0.0-SNAPSHOT (abc1234)", rs.getReportedVersion());
        assertEquals("25.0.1", rs.getReportedJava());
    }

    @Test
    public void aBlankCommitIsLeftOut() {
        RemoteSlave rs = new RemoteSlave("tarball");
        rs.setReportedVersions("5.0.0", "", "25");
        assertEquals("5.0.0", rs.getReportedVersion());
    }

    @Test
    public void aReconnectReplacesTheVersions() {
        RemoteSlave rs = new RemoteSlave("upgraded");
        rs.setReportedVersions("5.0.0", "aaa", "21");
        rs.setReportedVersions("5.0.1", "bbb", "25");
        assertEquals("5.0.1 (bbb)", rs.getReportedVersion());
        assertEquals("25", rs.getReportedJava());
    }

    @Test
    public void offlineSlaveKeepsTheOldMoreInfoAndToString() {
        RemoteSlave rs = new RemoteSlave("gone");
        rs.setReportedVersions("5.0.0", "aaa", "25");
        // no connection: same output as before the versions existed
        assertEquals("gone:offline", rs.moreInfo());
        assertEquals("gone:offline", rs.toString());
    }

    @Test
    public void slaveTextCannotAddReplyOrLogLines() {
        RemoteSlave rs = new RemoteSlave("odd");
        rs.setReportedVersions("5.0.0\r\n200- fake line", "abc\n", "25\u0000");
        assertEquals("5.0.0  200- fake line (abc)", rs.getReportedVersion());
        assertEquals("25", rs.getReportedJava());
        assertFalse(rs.getReportedVersion().contains("\n"));

        rs.setReportedVersions("x".repeat(500), null, " \t ");
        assertEquals(RemoteSlave.MAX_REPORTED_LENGTH, rs.getReportedVersion().length());
        assertEquals("unknown", rs.getReportedJava());
    }

    @Test
    public void versionMismatch() {
        assertNull(RemoteSlave.versionMismatch("s1", "5.0.0", "5.0.0"));
        assertNull(RemoteSlave.versionMismatch("s1", "unknown", "5.0.0"));
        assertNull(RemoteSlave.versionMismatch("s1", "5.0.0", "unknown"));
        assertEquals("Slave s1 runs DrFTPD 5.0.1 but the master runs 5.0.0",
                RemoteSlave.versionMismatch("s1", "5.0.1", "5.0.0"));
        String old = RemoteSlave.versionMismatch("s1", null, "5.0.0");
        assertNotNull(old);
        assertTrue(old.contains("did not report"), old);
    }
}
