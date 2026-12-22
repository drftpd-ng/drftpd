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

import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.slave.protocol.QueuedOperation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.drftpd.master.tests.JsonCompat.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Slaves as written by DrFTPD 4.x (json-compat fixtures), read through {@link SlaveManager}.
 */
public class JsonCompatSlaveTest {

    @TempDir
    File _root;

    private static class Manager extends SlaveManager {
        private final File _dir;

        Manager(File dir) {
            super("json compat test");
            _dir = dir;
        }

        @Override
        protected File getSlaveFile(String slaveName) {
            return new File(_dir, slaveName + ".json");
        }
    }

    private RemoteSlave readAndRoundTrip(String kind, String name) throws Exception {
        File dir = new File(_root, kind);
        copyTree(fixture("slaves/" + kind), dir.toPath());
        Manager sm = new Manager(dir);
        new DummyGlobalContext().setSlaveManager(sm);
        RemoteSlave slave = sm.getRemoteSlave(name);
        assertFinalTransientFieldsSet(slave);
        assertNotNull(slave._remergePaused);
        slave.writeToDisk();
        RemoteSlave again = new Manager(dir).getRemoteSlave(name);
        assertSameState(slave, again);
        return slave;
    }

    @Test
    public void generatedSlave() throws Exception {
        RemoteSlave slave = readAndRoundTrip("generated", "compatslave");
        assertEquals("compatslave", slave.getName());
        assertEquals(2, slave.getMasks().size());
        assertEquals("*@127.0.0.1", slave.getMasks().get(0).getMask());
        assertEquals("*@10.1.2.*", slave.getMasks().get(1).getMask());
        Properties p = (Properties) field(slave, "_keysAndValues");
        assertEquals(3, p.size());
        assertEquals("10.1.2.3", slave.getProperty("pasv_addr"));
        assertEquals("1700000000000", slave.getProperty("lastConnect"));
        assertEquals("1700000001000", slave.getProperty("lastOnline"));
        List<QueuedOperation> queue = new ArrayList<>(slave.getRenameQueue());
        assertEquals(2, queue.size());
        assertEquals("/TV/old.dir", queue.get(0).getSource());
        assertEquals("/TV/new.dir", queue.get(0).getDestination());
        assertEquals("/TV/deleted.file", queue.get(1).getSource());
        assertNull(queue.get(1).getDestination());
        assertArrayEquals(new long[]{5000000000L, 0, 0, 0}, (long[]) field(slave, "_uploadedBytes"));
        assertArrayEquals(new int[]{7, 0, 0, 0}, (int[]) field(slave, "_downloadedFiles"));
    }

    /** A real slave file of the test bed */
    @Test
    public void bedSlave() throws Exception {
        RemoteSlave slave = readAndRoundTrip("bed", "slave1");
        assertEquals("slave1", slave.getName());
        assertEquals("*@127.0.0.1", slave.getMasks().get(0).getMask());
        assertEquals("1796902245111", slave.getProperty("lastConnect"));
        assertEquals("1796902314833", slave.getProperty("lastOnline"));
        assertTrue(slave.getRenameQueue().isEmpty());
        assertArrayEquals(new long[]{151208012, 151208012, 151208012, 151208012}, (long[]) field(slave, "_uploadedBytes"));
    }
}
