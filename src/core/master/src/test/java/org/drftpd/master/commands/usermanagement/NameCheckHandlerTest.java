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
package org.drftpd.master.commands.usermanagement;

import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.usermanager.Group;
import org.drftpd.master.usermanager.NoSuchGroupException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.javabeans.BeanUserManager;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SITE GRPREN and SITE RENUSER with a refused new name answer an error and change nothing.
 */
public class NameCheckHandlerTest {

    @TempDir
    File _root;

    private BeanUserManager _um;
    private File _groups;
    private BaseFtpConnection _conn;

    @BeforeEach
    public void setUp() {
        File users = new File(_root, "users");
        _groups = new File(_root, "groups");
        assertTrue(users.mkdirs());
        assertTrue(_groups.mkdirs());
        _um = new BeanUserManager(users, _groups) {
            {
                _users = new HashMap<>();
                _groups = new HashMap<>();
            }
        };
        new DummyGlobalContext().setUserManager(_um);
        _conn = new BaseFtpConnection() {
            @Override
            public Group getGroupNull(String group) {
                try {
                    return _um.getGroupByName(group);
                } catch (Exception e) {
                    return null;
                }
            }

            @Override
            public User getUserNull(String user) {
                try {
                    return _um.getUserByName(user);
                } catch (Exception e) {
                    return null;
                }
            }
        };
    }

    private User user(String name, Group primary, Group secondary) throws Exception {
        User u = _um.createUser(name);
        u.setGroup(primary);
        if (secondary != null) {
            u.addSecondaryGroup(secondary);
        }
        u.commit();
        return u;
    }

    private CommandResponse grpren(String args) throws Exception {
        return new GroupManagementHandler().doSITE_GRPREN(new CommandRequest("SITE GRPREN", args,
                new DirectoryHandle("/"), "admin", _conn, new Properties()));
    }

    private CommandResponse renuser(String args) throws Exception {
        return new UserManagementHandler().doSITE_RENUSER(new CommandRequest("SITE RENUSER", args,
                new DirectoryHandle("/"), "admin", _conn, new Properties()));
    }

    @Test
    public void testGrprenRefusedNamesKeepMemberships() throws Exception {
        Group users = _um.createGroup("users");
        Group alpha = _um.createGroup("alpha");
        _um.createGroup("beta");
        User u = user("u1", users, alpha);

        assertEquals(501, grpren("alpha a/b").getCode());
        assertEquals(501, grpren("alpha ../x").getCode());
        assertEquals(500, grpren("alpha BETA").getCode());
        assertEquals(500, grpren("nosuchgroup newname").getCode());

        assertEquals("alpha", alpha.getName());
        assertTrue(u.isMemberOf("alpha"));
        assertEquals(List.of("alpha.json", "beta.json", "users.json"), List.of(_groups.list()).stream().sorted().toList());
        assertThrows(NoSuchGroupException.class, () -> _um.getGroupByName("a/b"));
    }

    @Test
    public void testGrprenOrdinaryName() throws Exception {
        Group users = _um.createGroup("users");
        Group alpha = _um.createGroup("alpha");
        User u = user("u1", users, alpha);

        assertEquals(200, grpren("alpha Alpha-2").getCode());
        assertEquals("Alpha-2", alpha.getName());
        assertTrue(u.isMemberOf("Alpha-2"));
        assertFalse(u.isMemberOf("alpha"));
        assertTrue(new File(_groups, "Alpha-2.json").isFile());
    }

    @Test
    public void testRenuserRefusedNames() throws Exception {
        Group users = _um.createGroup("users");
        User admin = user("admin", users, null);
        User alice = user("alice", users, null);
        user("bob", users, null);

        assertEquals(501, renuser("alice ../x").getCode());
        assertEquals(501, renuser("alice a:b").getCode());
        assertEquals(452, renuser("alice Bob").getCode());
        assertEquals(530, renuser("drftpd x").getCode());
        assertEquals("alice", alice.getName());
        assertSame(alice, _um.getUserByName("alice"));
        assertEquals("admin", admin.getName());
    }
}
