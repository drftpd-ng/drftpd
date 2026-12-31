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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class RemoteSlaveRemergeModeTest {

    @Test
    void absentModeIsNotInstantAndDoesNotThrow() {
        // partial.remerge.mode missing from master.conf used to NPE in makeAvailableAfterRemerge()
        assertFalse(RemoteSlave.isInstantRemerge(null));
    }

    @Test
    void instantIsCaseInsensitive() {
        assertTrue(RemoteSlave.isInstantRemerge("instant"));
        assertTrue(RemoteSlave.isInstantRemerge("INSTANT"));
    }

    @Test
    void otherModesAreNotInstant() {
        assertFalse(RemoteSlave.isInstantRemerge("off"));
        assertFalse(RemoteSlave.isInstantRemerge("connect"));
        assertFalse(RemoteSlave.isInstantRemerge("disconnect"));
        assertFalse(RemoteSlave.isInstantRemerge(""));
    }
}
