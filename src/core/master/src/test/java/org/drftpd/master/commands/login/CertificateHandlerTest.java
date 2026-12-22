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
package org.drftpd.master.commands.login;

import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.ImproperUsageException;
import org.drftpd.master.commands.usermanagement.UserManagementHandler;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.usermanager.Group;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.javabeans.BeanUserManager;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.HashMap;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/** SITE CERT and SITE CHANGE &lt;user&gt; cert */
public class CertificateHandlerTest {

    private static final String FP = "SHA256:" + "AB".repeat(32);

    @TempDir
    File _root;

    private BeanUserManager _um;
    private BaseFtpConnection _conn;
    private User _admin;
    private User _alice;

    @BeforeEach
    void setUp() throws Exception {
        File users = new File(_root, "users");
        File groups = new File(_root, "groups");
        assertTrue(users.mkdirs());
        assertTrue(groups.mkdirs());
        _um = new BeanUserManager(users, groups) {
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
        _admin = user("admin", _um.createGroup("siteop"));
        Group staff = _um.createGroup("staff");
        _alice = user("alice", staff);
        User gadmin = user("gadmin", staff);
        staff.addAdmin(gadmin);
        staff.commit();
    }

    private User user(String name, Group group) throws Exception {
        User u = _um.createUser(name);
        u.setGroup(group);
        u.commit();
        return u;
    }

    private CommandResponse cert(String as, String args, String selfadd) throws Exception {
        Properties props = new Properties();
        if (selfadd != null) {
            props.setProperty(CertificateHandler.SELF_ADD, selfadd);
        }
        return new CertificateHandler().doSITE_CERT(
                new CommandRequest("SITE CERT", args, new DirectoryHandle("/"), as, _conn, props));
    }

    private int change(String as, String args) throws Exception {
        return new UserManagementHandler().doSITE_CHANGEUSER(new CommandRequest("SITE CHANGE", args,
                new DirectoryHandle("/"), as, _conn, new Properties())).getCode();
    }

    @Test
    void showsTheCertificateOfTheConnection() throws Exception {
        assertTrue(cert("alice", null, null).getMessage().contains("No client certificate"));
        _conn.setObject(BaseFtpConnection.CLIENTCERT, FP);
        assertTrue(cert("alice", null, null).getMessage().contains("not on your account"));
        ClientCertificate.add(_alice, FP);
        assertTrue(cert("alice", null, null).getMessage().contains("is on your account"));
    }

    @Test
    void addNeedsThePermissionAndACertificate() throws Exception {
        assertEquals(550, cert("alice", "add", "*").getCode());
        _conn.setObject(BaseFtpConnection.CLIENTCERT, FP);
        // siteops only by default
        assertEquals(530, cert("alice", "add", null).getCode());
        assertFalse(ClientCertificate.isOnAccount(_alice, FP));
        assertEquals(200, cert("admin", "add", null).getCode());
        assertTrue(ClientCertificate.isOnAccount(_admin, FP));
        assertEquals(200, cert("alice", "add", "*").getCode());
        assertTrue(ClientCertificate.isOnAccount(_alice, FP));
    }

    @Test
    void addIsRefusedThroughABouncer() throws Exception {
        _conn.setObject(BaseFtpConnection.CLIENTCERT, FP);
        _conn.setObject(BaseFtpConnection.BOUNCERALLOWED, true);
        assertEquals(550, cert("alice", "add", "*").getCode());
        assertFalse(ClientCertificate.isOnAccount(_alice, FP));
    }

    @Test
    void delOnlyTouchesTheOwnAccount() throws Exception {
        ClientCertificate.add(_alice, FP);
        assertEquals(550, cert("admin", "del " + FP, null).getCode());
        assertEquals(501, cert("alice", "del nonsense", null).getCode());
        assertEquals(200, cert("alice", "del " + "ab:".repeat(31) + "ab", null).getCode());
        assertFalse(ClientCertificate.isOnAccount(_alice, FP));
    }

    @Test
    void listOfAnotherUserIsForSiteops() throws Exception {
        ClientCertificate.add(_alice, FP);
        assertEquals(200, cert("alice", "list", null).getCode());
        assertEquals(200, cert("alice", "list alice", null).getCode());
        assertEquals(530, cert("alice", "list admin", null).getCode());
        assertEquals(530, cert("gadmin", "list alice", null).getCode());
        assertTrue(cert("admin", "list alice", null).getMessage().startsWith("1 "));
        assertThrows(ImproperUsageException.class, () -> cert("alice", "nonsense", null));
    }

    @Test
    void siteopChangesTheCertificatesOfAUser() throws Exception {
        // as printed by openssl, and by a tool that uses spaces
        assertEquals(200, change("admin", "alice cert add " + "ab:".repeat(31) + "ab"));
        assertTrue(ClientCertificate.isOnAccount(_alice, FP));
        assertEquals(550, change("admin", "alice cert add " + FP));
        assertEquals(200, change("admin", "alice cert del " + "AB ".repeat(32).trim()));
        assertFalse(ClientCertificate.isOnAccount(_alice, FP));
        assertEquals(550, change("admin", "alice cert del " + FP));
        assertEquals(501, change("admin", "alice cert add 1234"));
        assertThrows(ImproperUsageException.class, () -> change("admin", "alice cert add"));
        assertThrows(ImproperUsageException.class, () -> change("admin", "alice cert nonsense " + FP));
    }

    @Test
    void changeIsForSiteopsAndOneUserAtATime() throws Exception {
        assertEquals(530, change("alice", "alice cert add " + FP));
        assertEquals(530, change("gadmin", "alice cert add " + FP));
        assertEquals(501, change("admin", "* cert add " + FP));
        assertEquals(501, change("admin", "=staff cert add " + FP));
        assertFalse(ClientCertificate.isOnAccount(_alice, FP));
    }
}
