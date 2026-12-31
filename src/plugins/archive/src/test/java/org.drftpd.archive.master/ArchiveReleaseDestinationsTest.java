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

import org.drftpd.archive.master.archivetypes.MoveReleaseOffSlavesToMostFreeSlaves;
import org.drftpd.archive.master.archivetypes.MoveReleaseToMostFreeSlaves;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.archive.master.ArchiveDestinationSelectionTest.TestSlave;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.FileNotFoundException;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An archived release stays archived when the free space ranking of the pool changes, and the
 * destinations are picked once per release.
 */
class ArchiveReleaseDestinationsTest {
    private final Map<String, TestSlave> slaves = new HashMap<>();
    private Properties config;

    @BeforeEach
    void setUp() {
        slaves.put("Slave0", new TestSlave("Slave0", 500));
        slaves.put("SlaveA", new TestSlave("SlaveA", 300));
        slaves.put("SlaveB", new TestSlave("SlaveB", 100));
        slaves.put("Src", new TestSlave("Src", 900));
        MoveReleaseOffMultipleSlavesToSpecificSlavesTest.GC.getGlobalContext()
                .setSlaveManager(new ArchiveDestinationSelectionTest.Manager(slaves));
        config = new Properties();
        config.setProperty("1.numofslaves", "1");
        config.setProperty("1.slavename.1", "Slave0");
        config.setProperty("1.slavename.2", "SlaveA");
        config.setProperty("1.slavename.3", "SlaveB");
        config.setProperty("1.offofslave.1", "Src");
    }

    private static MoveReleaseOffMultipleSlavesToSpecificSlavesTest.TestArchive archive() {
        return new MoveReleaseOffMultipleSlavesToSpecificSlavesTest.TestArchive();
    }

    private static MoveReleaseOffMultipleSlavesToSpecificSlavesTest.Section section() {
        return new MoveReleaseOffMultipleSlavesToSpecificSlavesTest.Section(new DirectoryHandle("/movies"));
    }

    private class Probe extends MoveReleaseToMostFreeSlaves {
        Probe() {
            super(archive(), section(), config, 1);
        }

        boolean archived(DirectoryHandle dir) throws Exception {
            return isArchivedDir(dir);
        }

        List<org.drftpd.jobs.master.Job> send(DirectoryHandle dir, Set<RemoteSlave> dest) throws FileNotFoundException {
            return recursiveSend(dir, dest);
        }
    }

    private class OffProbe extends MoveReleaseOffSlavesToMostFreeSlaves {
        OffProbe() {
            super(archive(), section(), config, 1);
        }

        List<org.drftpd.jobs.master.Job> send(DirectoryHandle dir, Set<RemoteSlave> dest) throws FileNotFoundException {
            return recursiveSend(dir, dest);
        }
    }

    private static class FakeFile extends FileHandle {
        private final Set<RemoteSlave> holders;

        FakeFile(String path, Set<RemoteSlave> holders) {
            super(path);
            this.holders = holders;
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public Set<RemoteSlave> getSlaves() {
            return holders;
        }

        @Override
        public Set<String> getSlaveNames() {
            Set<String> names = new HashSet<>();
            holders.forEach(r -> names.add(r.getName()));
            return names;
        }
    }

    private static class FakeDir extends DirectoryHandle {
        private final Set<FileHandle> files = new HashSet<>();

        FakeDir(FileHandle... f) {
            super("/movies/Some.Release");
            files.addAll(Arrays.asList(f));
        }

        @Override
        public Set<FileHandle> getFilesUnchecked() {
            return files;
        }

        @Override
        public Set<DirectoryHandle> getDirectoriesUnchecked() {
            return Collections.emptySet();
        }
    }

    private Set<RemoteSlave> on(String... names) {
        Set<RemoteSlave> set = new HashSet<>();
        for (String n : names) {
            set.add(slaves.get(n));
        }
        return set;
    }

    // Characterization: pool == top slaves, the release on them counts as archived, as before.
    @Test
    void releaseOnTheMostFreeSlavesIsArchived() throws Exception {
        Probe type = new Probe();
        assertTrue(type.archived(new FakeDir(new FakeFile("/a", on("Slave0")))));
        assertFalse(type.archived(new FakeDir(new FakeFile("/a", on("Src")))));
        assertFalse(type.archived(new FakeDir(new FakeFile("/a", on("Slave0")), new FakeFile("/b", on("Src")))));
        config.setProperty("1.numofslaves", "2");
        Probe two = new Probe();
        assertTrue(two.archived(new FakeDir(new FakeFile("/a", on("Slave0", "SlaveA")))));
        assertFalse(two.archived(new FakeDir(new FakeFile("/a", on("Slave0")))));
    }

    // The bug: the ranking changed after archiving, the release is on a pool slave that is not the top one.
    @Test
    void releaseStaysArchivedWhenTheRankingChanges() throws Exception {
        Probe type = new Probe();
        FakeDir dir = new FakeDir(new FakeFile("/a", on("SlaveB")));
        assertTrue(type.archived(dir));
        slaves.get("SlaveB").free = 5;
        assertTrue(type.archived(dir));
        config.setProperty("1.numofslaves", "2");
        Probe two = new Probe();
        assertTrue(two.archived(new FakeDir(new FakeFile("/a", on("SlaveA", "SlaveB")))));
        assertFalse(two.archived(new FakeDir(new FakeFile("/a", on("SlaveB", "Src")))));
    }

    @Test
    void oneDestinationSetIsUsedForEveryFile() throws Exception {
        FakeDir dir = new FakeDir(new FakeFile("/a", on("Src")), new FakeFile("/b", on("Src")));
        OffProbe off = new OffProbe();
        Set<RemoteSlave> picked = off.findDestinationSlaves();
        slaves.get("SlaveA").free = 10000; // ranking changes mid-run
        for (var job : off.send(dir, picked)) {
            assertEquals(Set.of("Slave0"), job.getDestinationSlaves());
        }
        Probe plain = new Probe();
        for (var job : plain.send(dir, on("SlaveB"))) {
            assertEquals(Set.of("SlaveB"), job.getDestinationSlaves());
        }
        assertEquals(2, plain.send(dir, on("SlaveB")).size());
    }

    @Test
    void sendRefusesShortDestinationSets() {
        config.setProperty("1.numofslaves", "2");
        Probe type = new Probe();
        assertThrows(IllegalStateException.class, () -> type.send(Set.of()));
        assertThrows(IllegalStateException.class, () -> type.send(on("Slave0")));
    }
}
