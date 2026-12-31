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
package org.drftpd.archive.master;

import org.drftpd.archive.master.archivetypes.ArchiveType;
import org.drftpd.archive.master.archivetypes.MoveReleaseOffSlavesToMostFreeSlaves;
import org.drftpd.archive.master.archivetypes.MoveReleaseToMostFreeSlaves;
import org.drftpd.common.slave.DiskStatus;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.slavemanagement.SlaveManager;
import org.drftpd.master.slavemanagement.SlaveStatus;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.slave.exceptions.ObjectNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Destination choice of the "most free" archive types: it must stay within the configured pool.
 */
class ArchiveDestinationSelectionTest {
    final Map<String, TestSlave> slaves = new HashMap<>();
    private Properties config;

    @BeforeEach
    void setUp() {
        slaves.put("Slave0", new TestSlave("Slave0", 500));
        slaves.put("SlaveA", new TestSlave("SlaveA", 300));
        slaves.put("SlaveB", new TestSlave("SlaveB", 100));
        slaves.put("Other", new TestSlave("Other", 1000));
        slaves.put("Src", new TestSlave("Src", 900));
        MoveReleaseOffMultipleSlavesToSpecificSlavesTest.GC.getGlobalContext().setSlaveManager(new Manager(slaves));
        config = new Properties();
        config.setProperty("1.numofslaves", "1");
        config.setProperty("1.slavename.1", "Slave0");
        config.setProperty("1.slavename.2", "SlaveA");
        config.setProperty("1.slavename.3", "SlaveB");
        config.setProperty("1.offofslave.1", "Src");
    }

    private ArchiveType type(boolean off) {
        MoveReleaseOffMultipleSlavesToSpecificSlavesTest.TestArchive archive = new MoveReleaseOffMultipleSlavesToSpecificSlavesTest.TestArchive();
        MoveReleaseOffMultipleSlavesToSpecificSlavesTest.Section section = new MoveReleaseOffMultipleSlavesToSpecificSlavesTest.Section(new DirectoryHandle("/movies"));
        return off ? new MoveReleaseOffSlavesToMostFreeSlaves(archive, section, config, 1)
                : new MoveReleaseToMostFreeSlaves(archive, section, config, 1);
    }

    // Characterization: the pool holds the top slaves, the result is what the old code returned.
    @Test
    void poolHoldingTheTopSlavesGivesTheSameResultAsBefore() {
        // old code: findSlavesBySpace(n) over all slaves, then intersect with the pool
        slaves.get("Other").free = 50;
        slaves.get("Src").free = 40;
        assertEquals(Set.of(slaves.get("Slave0")), type(false).findDestinationSlaves());
        assertEquals(Set.of(slaves.get("Slave0")), type(true).findDestinationSlaves());
        config.setProperty("1.numofslaves", "2");
        assertEquals(Set.of(slaves.get("Slave0"), slaves.get("SlaveA")), type(false).findDestinationSlaves());
        assertEquals(Set.of(slaves.get("Slave0"), slaves.get("SlaveA")), type(true).findDestinationSlaves());
        config.setProperty("1.numofslaves", "3");
        assertEquals(Set.of(slaves.get("Slave0"), slaves.get("SlaveA"), slaves.get("SlaveB")), type(false).findDestinationSlaves());
    }

    @Test
    void offlinePoolSlaveIsSkipped() {
        slaves.get("Slave0").online = false;
        slaves.get("Other").free = 50;
        assertEquals(Set.of(slaves.get("SlaveA")), type(false).findDestinationSlaves());
    }

    // The bug: slaves outside the pool with more space must not displace pool members.
    @Test
    void slavesOutsideThePoolDoNotDisplacePoolMembers() {
        // old code: top-1 over all slaves is Other, which is not in the pool -> empty result
        assertEquals(Set.of(slaves.get("Slave0")), type(false).findDestinationSlaves());
        assertEquals(Set.of(slaves.get("Slave0")), type(true).findDestinationSlaves());
        config.setProperty("1.numofslaves", "2");
        assertEquals(Set.of(slaves.get("Slave0"), slaves.get("SlaveA")), type(true).findDestinationSlaves());
    }

    @Test
    void equalFreeSpaceKeepsBothSlaves() {
        slaves.get("SlaveA").free = 500;
        config.setProperty("1.numofslaves", "2");
        assertEquals(Set.of(slaves.get("Slave0"), slaves.get("SlaveA")), type(false).findDestinationSlaves());
    }

    @Test
    void shortOrEmptyDestinationSetsAreRejected() {
        config.setProperty("1.numofslaves", "2");
        ArchiveType archive = type(false);
        assertFalse(archive.hasEnoughDestinations(null));
        assertFalse(archive.hasEnoughDestinations(Set.of()));
        assertFalse(archive.hasEnoughDestinations(Set.of(slaves.get("Slave0"))));
        assertTrue(archive.hasEnoughDestinations(Set.of(slaves.get("Slave0"), slaves.get("SlaveA"))));
        slaves.get("Slave0").online = false;
        slaves.get("SlaveA").online = false;
        slaves.get("SlaveB").online = false;
        assertTrue(archive.findDestinationSlaves().isEmpty());
    }

    static class Manager extends SlaveManager {
        private final Map<String, TestSlave> slaves;

        Manager(Map<String, TestSlave> slaves) {
            super("test");
            this.slaves = slaves;
            _rSlaves = new HashMap<>(slaves);
        }

        @Override
        public RemoteSlave getRemoteSlave(String name) throws ObjectNotFoundException {
            RemoteSlave slave = slaves.get(name);
            if (slave == null) {
                throw new ObjectNotFoundException();
            }
            return slave;
        }
    }

    static class TestSlave extends RemoteSlave {
        long free;
        boolean online = true;

        TestSlave(String name, long free) {
            super(name);
            this.free = free;
        }

        @Override
        public SlaveStatus getSlaveStatusAvailable() throws SlaveUnavailableException {
            if (!online) {
                throw new SlaveUnavailableException("offline");
            }
            return new SlaveStatus(new DiskStatus(free, 2000), 0, 0, 0, 0, 0, 0);
        }
    }
}
