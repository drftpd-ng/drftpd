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
package org.drftpd.master;

import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.tests.DummySlaveManager;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.javabeans.BeanUserManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * max_logins and max_logins_ip also hold for connections that are between USER and PASS at the same time.
 */
class MasterLoginLimitTest {

    @TempDir
    File _root;

    private GlobalContext _previous;
    private Master _master;
    private User _bob;

    private static class TestManager extends BeanUserManager {
        TestManager(File users, File groups) {
            super(users, groups);
            _users = new HashMap<>();
            _groups = new HashMap<>();
        }
    }

    private static class Connection extends BaseFtpConnection {
        private final InetAddress _address;

        Connection(String address) throws Exception {
            _address = InetAddress.getByName(address);
            setUser("bob");
        }

        @Override
        public InetAddress getClientAddress() {
            return _address;
        }

        @Override
        public void setAuthenticated(boolean authenticated) {
            _authenticated = authenticated; // there is no thread to name
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        File users = new File(_root, "users");
        File groups = new File(_root, "groups");
        assertTrue(users.mkdirs() && groups.mkdirs());
        TestManager um = new TestManager(users, groups);
        _previous = GlobalContext._gctx;
        DummyGlobalContext gctx = new DummyGlobalContext();
        gctx.setUserManager(um);
        gctx.setSlaveManager(new DummySlaveManager() {
            @Override
            public void addShutdownHook() {
            }
        });
        _master = new Master();
        _bob = um.createUser("bob");
        _bob.getKeyedMap().setObject(UserManagement.MAXLOGINS, 0);
        _bob.getKeyedMap().setObject(UserManagement.MAXLOGINSIP, 0);
    }

    @AfterEach
    void tearDown() {
        GlobalContext._gctx = _previous;
    }

    @SuppressWarnings("unchecked")
    private Connection connect(String address) throws Exception {
        Connection conn = new Connection(address);
        Field conns = Master.class.getDeclaredField("_conns");
        conns.setAccessible(true);
        ((List<BaseFtpConnection>) conns.get(_master)).add(conn);
        return conn;
    }

    @Test
    void maxLoginsHoldsForConnectionsThatWaitForThePassword() throws Exception {
        _bob.getKeyedMap().setObject(UserManagement.MAXLOGINS, 2);
        List<Connection> conns = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            conns.add(connect("192.0.2." + i));
        }

        // all at once: the check and the login are one step
        IntStream.range(0, 6).parallel().forEach(i -> _master.completeLogin(conns.get(i), _bob));

        assertEquals(2, conns.stream().filter(BaseFtpConnection::isAuthenticated).count());
        Connection next = connect("192.0.2.9");
        assertTrue(_master.completeLogin(next, _bob).getMessage().contains("restricted to 2 simultaneous logins"));
        conns.forEach(c -> c.setAuthenticated(false));
        assertNull(_master.completeLogin(next, _bob));
    }

    @Test
    void maxLoginsIpCountsTheSameAddressOnly() throws Exception {
        _bob.getKeyedMap().setObject(UserManagement.MAXLOGINSIP, 1);

        assertNull(_master.completeLogin(connect("192.0.2.1"), _bob));
        assertNotNull(_master.completeLogin(connect("192.0.2.1"), _bob));
        assertNull(_master.completeLogin(connect("192.0.2.2"), _bob));
    }

    @Test
    void theConnectionItselfIsNotCounted() throws Exception {
        _bob.getKeyedMap().setObject(UserManagement.MAXLOGINS, 1);
        Connection conn = connect("192.0.2.1");

        assertNull(_master.completeLogin(conn, _bob));
        assertNull(_master.completeLogin(conn, _bob), "PASS sent twice");
    }
}
