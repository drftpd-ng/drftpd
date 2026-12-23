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
package org.drftpd.master.usermanager.javabeans;

import org.drftpd.master.usermanager.Group;
import org.drftpd.master.usermanager.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A save can wait about one second for a file that another program has open. A purge or a rename during that
 * time must not be undone by it.
 */
public class BeanSaveRaceTest {

    @TempDir
    File _root;

    private File _users;
    private File _groups;
    private TestManager _um;
    private Thread _save;
    private Thread _change;

    /** Stops the save thread between its check and the write of the file. */
    private static final class TestManager extends BeanUserManager {
        private final CountDownLatch _saving = new CountDownLatch(1);
        private final CountDownLatch _goOn = new CountDownLatch(1);
        private volatile Thread _stopped;

        private TestManager(File users, File groups) {
            super(users, groups);
            _users = new HashMap<>();
            _groups = new HashMap<>();
        }

        private void stopHere() {
            if (Thread.currentThread() == _stopped) {
                _saving.countDown();
                try {
                    assertTrue(_goOn.await(20, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
    }

    /** User and group whose name is asked for by the write itself, after the check. */
    private static final class SlowUser extends BeanUser {
        private final transient TestManager _tm;

        private SlowUser(TestManager um, String name) {
            super(um, name);
            _tm = um;
        }

        @Override
        public String getName() {
            String name = super.getName();
            if (_tm != null) {
                _tm.stopHere();
            }
            return name;
        }
    }

    private static final class SlowGroup extends BeanGroup {
        private final transient TestManager _tm;

        private SlowGroup(TestManager um, String name) {
            super(um, name);
            _tm = um;
        }

        @Override
        public String getName() {
            String name = super.getName();
            if (_tm != null) {
                _tm.stopHere();
            }
            return name;
        }
    }

    @BeforeEach
    public void setUp() {
        _users = new File(_root, "users");
        _groups = new File(_root, "groups");
        assertTrue(_users.mkdirs());
        assertTrue(_groups.mkdirs());
        _um = new TestManager(_users, _groups);
    }

    @AfterEach
    public void tearDown() throws Exception {
        _um._goOn.countDown();
        for (Thread t : new Thread[]{_save, _change}) {
            if (t != null) {
                t.join(20000);
            }
        }
    }

    /** Runs change while a save is between its check and the write, then lets the save go on. */
    private void changeDuring(Runnable save, Runnable change) throws Exception {
        _save = new Thread(save, "save");
        _um._stopped = _save;
        _save.start();
        assertTrue(_um._saving.await(20, TimeUnit.SECONDS));
        _change = new Thread(change, "change");
        _change.start();
        // without the lock the change is over by now, with it the change waits for the save
        _change.join(500);
        _um._goOn.countDown();
        _save.join(20000);
        _change.join(20000);
        assertFalse(_save.isAlive() || _change.isAlive(), "deadlock");
    }

    private static Runnable run(java.util.concurrent.Callable<?> c) {
        return () -> {
            try {
                c.call();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
    }

    @Test
    public void testPurgedUserStaysPurged() throws Exception {
        SlowUser bob = new SlowUser(_um, "bob");
        bob.writeToDisk();
        changeDuring(bob::commit, bob::purge);
        assertEquals(List.of(), List.of(_users.list()));
    }

    @Test
    public void testRenamedUserHasOneFile() throws Exception {
        SlowUser bob = new SlowUser(_um, "bob");
        bob.writeToDisk();
        changeDuring(bob::commit, run(() -> {
            bob.rename("carol");
            return null;
        }));
        assertEquals(List.of("carol.json"), List.of(_users.list()));
    }

    @Test
    public void testPurgedGroupStaysPurged() throws Exception {
        SlowGroup group = new SlowGroup(_um, "team");
        group.writeToDisk();
        changeDuring(group::commit, group::purge);
        assertEquals(List.of(), List.of(_groups.list()));
    }

    @Test
    public void testRenamedGroupHasOneFile() throws Exception {
        SlowGroup group = new SlowGroup(_um, "team");
        group.writeToDisk();
        changeDuring(group::commit, run(() -> {
            group.rename("crew");
            return null;
        }));
        assertEquals(List.of("crew.json"), List.of(_groups.list()));
    }

    @Test
    public void testUserAndGroupLoadedFromDiskCanBeSavedRenamedAndPurged() throws Exception {
        new BeanUser(_um, "bob").writeToDisk();
        new BeanGroup(_um, "team").writeToDisk();
        User bob = _um.loadUser("bob");
        Group team = _um.loadGroup("team");
        bob.commit();
        team.commit();
        bob.rename("carol");
        team.rename("crew");
        assertEquals(List.of("carol.json"), List.of(_users.list()));
        assertEquals(List.of("crew.json"), List.of(_groups.list()));
        bob.purge();
        team.purge();
        assertEquals(List.of(), List.of(_users.list()));
        assertEquals(List.of(), List.of(_groups.list()));
    }

    @Test
    public void testFailedRenameKeepsTheName() throws Exception {
        // nothing on disk to delete, so deleteUser fails
        BeanUser bob = new BeanUser(_um, "bob");
        assertThrows(RuntimeException.class, () -> bob.rename("carol"));
        assertEquals("bob", bob.getName());
        BeanGroup team = new BeanGroup(_um, "team");
        assertThrows(RuntimeException.class, () -> team.rename("crew"));
        assertEquals("team", team.getName());
    }
}
