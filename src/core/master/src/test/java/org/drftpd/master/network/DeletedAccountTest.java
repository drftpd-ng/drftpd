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
package org.drftpd.master.network;

import org.drftpd.master.GlobalContext;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.javabeans.BeanUserManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A connection notices that its user has been deleted.
 */
class DeletedAccountTest {

    @TempDir
    File _root;

    private GlobalContext _previous;
    private TestManager _um;
    private User _bob;
    private BaseFtpConnection _conn;

    private static class TestManager extends BeanUserManager {
        TestManager(File users, File groups) {
            super(users, groups);
            _users = new HashMap<>();
            _groups = new HashMap<>();
        }

        void forget(String name) {
            _users.remove(name);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        File users = new File(_root, "users");
        File groups = new File(_root, "groups");
        assertTrue(users.mkdirs() && groups.mkdirs());
        _um = new TestManager(users, groups);
        _previous = Contexts.current();
        new DummyGlobalContext().setUserManager(_um);
        _bob = _um.createUser("bob");
        _conn = new BaseFtpConnection() {
        };
        _conn.setUser("bob");
        _conn._authenticated = true;
    }

    @AfterEach
    void tearDown() {
        Contexts.restore(_previous);
    }

    /** _gctx is protected */
    private abstract static class Contexts extends GlobalContext {
        static GlobalContext current() {
            return _gctx;
        }

        static void restore(GlobalContext gctx) {
            _gctx = gctx;
        }
    }

    @Test
    void aDeletedUserIsNoticed() {
        assertFalse(_conn.isAccountDeleted());
        _bob.setDeleted(true);
        assertTrue(_conn.isAccountDeleted());
        _bob.setDeleted(false); // SITE READDUSER
        assertFalse(_conn.isAccountDeleted());
    }

    @Test
    void aPurgedUserIsNoticed() {
        _um.forget("bob");
        assertTrue(_conn.isAccountDeleted());
    }

    @Test
    void aConnectionWithoutALoginIsLeftAlone() {
        _bob.setDeleted(true);
        _conn._authenticated = false;
        assertFalse(_conn.isAccountDeleted());
    }
}
