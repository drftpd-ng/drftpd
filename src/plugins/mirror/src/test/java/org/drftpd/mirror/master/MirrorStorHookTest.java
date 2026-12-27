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
package org.drftpd.mirror.master;

import org.drftpd.jobs.master.Job;
import org.drftpd.jobs.master.JobManager;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.network.Session;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.slavemanagement.SlaveManager;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An upload gets its mirror job also when the other slaves are offline at that moment.
 */
public class MirrorStorHookTest {

    private static final Path CONF = Path.of("config", "plugins", "mirror.conf");

    private final List<Job> _added = new ArrayList<>();

    private static class TestContext extends GlobalContext {
        TestContext(String... slaves) {
            _gctx = this;
            _slaveManager = new TestSlaveManager(slaves);
        }
    }

    /** All its slaves are offline: they have no connection */
    private static class TestSlaveManager extends SlaveManager {
        private final List<RemoteSlave> _list = new ArrayList<>();

        TestSlaveManager(String... slaves) {
            super("Test Framework");
            for (String slave : slaves) {
                _list.add(new RemoteSlave(slave));
            }
        }

        @Override
        public List<RemoteSlave> getSlaves() {
            return _list;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(CONF.getParent());
    }

    @AfterAll
    static void tearDown() throws Exception {
        Files.deleteIfExists(CONF);
    }

    private static Session session() {
        return new Session() {
            @Override
            public User getUserNull(String user) {
                return null;
            }

            @Override
            public boolean isSecure() {
                return false;
            }

            @Override
            public void printOutput(Object o) {
            }

            @Override
            public void printOutput(int code, Object o) {
            }
        };
    }

    /** Uploads a file to slave s1 and returns the destination slaves of its mirror job, or null without a job */
    private Set<String> upload(String conf) throws Exception {
        Files.writeString(CONF, conf);
        MirrorHooks hooks = new MirrorHooks() {
            @Override
            public JobManager getJobManager() {
                return new JobManager() {
                    @Override
                    public synchronized void addJobToQueue(Job job) {
                        _added.add(job);
                    }
                };
            }
        };
        DirectoryHandle dir = new DirectoryHandle("/GAMES") {
            @Override
            public FileHandle getFileUnchecked(String name) {
                return new FileHandle("/GAMES/" + name) {
                    @Override
                    public Set<String> getSlaveNames() {
                        return Set.of("s1");
                    }
                };
            }
        };
        hooks.doSTORPostHook(new CommandRequest("STOR", "a.rar", dir, "bob", session(), new Properties()),
                new CommandResponse(226, "done"));
        return _added.isEmpty() ? null : new TreeSet<>(_added.get(0).getDestinationSlaves());
    }

    @Test
    void offlineSlavesAreDestinationsToo() throws Exception {
        new TestContext("s1", "s2", "s3");
        assertEquals(Set.of("s1", "s2", "s3"), upload("1.nbrOfMirrors=2\n1.path1=.*\n"));
    }

    @Test
    void excludedSlavesAreNot() throws Exception {
        new TestContext("s1", "s2", "s3");
        assertEquals(Set.of("s1", "s3"), upload("1.nbrOfMirrors=2\n1.path1=.*\n1.excludeSlaves=s2\n"));
    }

    @Test
    void theSlaveWithTheFileCountsOnce() throws Exception {
        new TestContext("s1");
        assertEquals(null, upload("1.nbrOfMirrors=2\n1.path1=.*\n"));
        assertEquals(null, upload("1.nbrOfMirrors=2\n1.path1=.*\n1.slaves=s1\n"));
    }
}
