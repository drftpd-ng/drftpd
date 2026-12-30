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
package org.drftpd.jobs.master;

import org.drftpd.master.GlobalContext;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.slavemanagement.SlaveManager;
import org.drftpd.master.vfs.FileHandle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A job whose remaining slaves are all offline waits, and does not keep the jobs after it from being done.
 */
public class WaitingJobTest {

    private static class TestContext extends GlobalContext {
        TestContext(SlaveManager slaves) {
            _gctx = this;
            _slaveManager = slaves;
        }
    }

    private static class TestSlaveManager extends SlaveManager {
        private final Map<String, RemoteSlave> _slaves;

        TestSlaveManager(Map<String, RemoteSlave> slaves) {
            super("Test Framework");
            _slaves = slaves;
        }

        @Override
        public RemoteSlave getRemoteSlave(String name) {
            return _slaves.get(name);
        }
    }

    private static class TestSlave extends RemoteSlave {
        private boolean _available;

        TestSlave(String name, boolean available) {
            super(name);
            _available = available;
        }

        @Override
        public boolean isAvailable() {
            return _available;
        }
    }

    private static class StubFile extends FileHandle {
        private final Set<RemoteSlave> _slaves;

        StubFile(String path, RemoteSlave... slaves) {
            super(path);
            _slaves = new HashSet<>(Arrays.asList(slaves));
        }

        @Override
        public Set<RemoteSlave> getSlaves() {
            return _slaves;
        }

        @Override
        public Set<String> getSlaveNames() {
            Set<String> names = new HashSet<>();
            _slaves.forEach(slave -> names.add(slave.getName()));
            return names;
        }

        @Override
        public Collection<RemoteSlave> getAvailableSlaves() {
            List<RemoteSlave> available = new ArrayList<>(_slaves);
            available.removeIf(slave -> !slave.isAvailable());
            return available;
        }
    }

    private final TestSlave _s1 = new TestSlave("s1", true);
    private final TestSlave _s2 = new TestSlave("s2", true);
    private final TestSlave _s3 = new TestSlave("s3", false);
    private final List<String> _all = List.of("s1", "s2", "s3");
    private JobManager _jobs;

    @BeforeEach
    void setUp() throws Exception {
        new TestContext(new TestSlaveManager(Map.of("s1", _s1, "s2", _s2, "s3", _s3)));
        _jobs = new JobManager();
        Field queue = JobManager.class.getDeclaredField("_queuedJobSet");
        queue.setAccessible(true);
        queue.set(_jobs, new TreeSet<>(new JobComparator()));
    }

    private Job next() {
        return _jobs.getNextJob(new HashSet<>(), new HashSet<>());
    }

    @Test
    void aJobThatOnlyNeedsAnOfflineSlaveWaits() {
        Job waiting = new Job(new StubFile("/a", _s1, _s2), _all, 5, 3);
        _jobs.addJobToQueue(waiting);
        assertNull(next());
        assertEquals(1, _jobs.getAllJobsFromQueue().size());

        _s3._available = true;
        assertSame(waiting, next());
        _s3.setRemerging(true);
        assertNull(next());
    }

    @Test
    void theJobsAfterItAreDone() {
        _jobs.addJobToQueue(new Job(new StubFile("/a", _s1, _s2), _all, 5, 3));
        Job second = new Job(new StubFile("/b", _s1), _all, 3, 3);
        _jobs.addJobToQueue(second);
        assertSame(second, next());
    }
}
