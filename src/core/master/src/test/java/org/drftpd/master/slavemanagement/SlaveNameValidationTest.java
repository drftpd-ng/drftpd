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

import org.drftpd.slave.exceptions.ObjectNotFoundException;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A slave name must be checked before it is used in the path of a slave file, and the name a slave sends
 * before it is authenticated must never lead to a file being read.
 */
public class SlaveNameValidationTest {

    private static SlaveManager manager() {
        SlaveManager sm = new SlaveManager("SlaveNameValidationTest");
        sm._rSlaves = new ConcurrentHashMap<>();
        return sm;
    }

    @Test
    public void validNames() {
        for (String name : new String[]{"slave1", "SLAVE-01", "my_slave", "a", "slave.eu", "-x", "1"}) {
            assertTrue(SlaveManager.isValidSlaveName(name), name);
        }
        assertTrue(SlaveManager.isValidSlaveName("a".repeat(128)));
    }

    @Test
    public void invalidNames() {
        for (String name : new String[]{null, "", ".", "..", ".hidden", "../x", "..\\x", "a/b", "a\\b", "/etc/x",
                "a b", "a\nb", "a\u0000b", "slave:1", "a%2fb", "é"}) {
            assertFalse(SlaveManager.isValidSlaveName(name), String.valueOf(name));
        }
        assertFalse(SlaveManager.isValidSlaveName("a".repeat(129)));
    }

    @Test
    public void invalidNameIsNotLookedUpOnDisk() {
        SlaveManager sm = manager();
        assertThrows(ObjectNotFoundException.class, () -> sm.getRemoteSlave("../../../tmp/x"));
        assertThrows(ObjectNotFoundException.class, () -> sm.getRemoteSlave("a/b"));
        assertThrows(ObjectNotFoundException.class, () -> sm.getRemoteSlave(""));
    }

    @Test
    public void handshakeOnlyFindsLoadedSlaves() throws Exception {
        SlaveManager sm = manager();
        RemoteSlave slave = new RemoteSlave("slave1");
        sm.addSlave(slave);
        assertSame(slave, sm.getLoadedSlave("slave1"));
        // valid but not loaded: refused without reading userdata/slaves/
        assertThrows(ObjectNotFoundException.class, () -> sm.getLoadedSlave("slave2"));
        assertThrows(ObjectNotFoundException.class, () -> sm.getLoadedSlave("../slave1"));
        assertThrows(ObjectNotFoundException.class, () -> sm.getLoadedSlave(null));
    }

    @Test
    public void newSlaveRefusesInvalidNames() {
        SlaveManager sm = manager();
        assertThrows(IllegalArgumentException.class, () -> sm.newSlave("../x"));
        assertThrows(IllegalArgumentException.class, () -> sm.newSlave(".x"));
        assertTrue(sm._rSlaves.isEmpty());
    }
}
