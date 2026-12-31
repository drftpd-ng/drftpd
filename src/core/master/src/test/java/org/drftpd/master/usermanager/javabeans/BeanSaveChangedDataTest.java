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

import org.drftpd.master.tests.ChangingMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.*;

/** A key added to the data of a user or group during a save, for example by the first login, must not stop the save. */
public class BeanSaveChangedDataTest {

    @TempDir
    File _root;

    private TestManager _um;
    private final ChangingMap _data = new ChangingMap();

    private static final class TestManager extends BeanUserManager {
        private TestManager(File users, File groups) {
            super(users, groups);
            _users = new HashMap<>();
            _groups = new HashMap<>();
        }
    }

    @BeforeEach
    public void setUp() {
        File users = new File(_root, "users");
        File groups = new File(_root, "groups");
        assertTrue(users.mkdirs());
        assertTrue(groups.mkdirs());
        _um = new TestManager(users, groups);
    }

    @Test
    public void user() throws Exception {
        BeanUser bob = new BeanUser(_um, "bob");
        bob.setKeyedMap(_data);
        _data.changeWhenReadBy(Thread.currentThread());
        bob.writeToDisk();
        _data.checkChanges();
        assertTrue(_um.getUserFile("bob").length() > 0);
    }

    @Test
    public void userWithoutData() throws Exception {
        BeanUser bob = new BeanUser(_um, "bob");
        bob.setKeyedMap(null);
        bob.writeToDisk();
        assertTrue(_um.getUserFile("bob").length() > 0);
    }

    @Test
    public void group() throws Exception {
        BeanGroup team = new BeanGroup(_um, "team");
        team.setKeyedMap(_data);
        _data.changeWhenReadBy(Thread.currentThread());
        team.writeToDisk();
        _data.checkChanges();
        assertTrue(_um.getGroupFile("team").length() > 0);
    }
}
