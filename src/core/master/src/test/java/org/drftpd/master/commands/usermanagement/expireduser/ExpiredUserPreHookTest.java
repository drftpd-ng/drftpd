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
package org.drftpd.master.commands.usermanagement.expireduser;

import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.login.LoginHandler;
import org.drftpd.master.commands.usermanagement.expireduser.metadata.ExpiredUserData;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.tests.DummyGroup;
import org.drftpd.master.tests.DummyUser;
import org.drftpd.master.tests.DummyUserManager;
import org.drftpd.master.usermanager.Group;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The expiry check made before USER must look at the user that USER logs in as,
 * also when the name is given with the kill-ghosts prefix ("USER !name").
 */
public class ExpiredUserPreHookTest {

    private static final long DAY = 24L * 60 * 60 * 1000;

    private final ExpiredUserPreHook _hook = new ExpiredUserPreHook();

    /** Returns users by their exact name only, like a real user manager. */
    private static class NamedUserManager extends DummyUserManager {
        private final Map<String, User> _byName = new HashMap<>();

        void add(User user) {
            _byName.put(user.getName(), user);
        }

        @Override
        public User getUserByNameUnchecked(String username) throws NoSuchUserException {
            User user = _byName.get(username);
            if (user == null) {
                throw new NoSuchUserException("No such user " + username);
            }
            return user;
        }

        @Override
        public Group getGroupByNameUnchecked(String groupname) {
            return new DummyGroup(groupname, this);
        }
    }

    @BeforeEach
    void setUp() {
        NamedUserManager um = new NamedUserManager();
        um.add(newUser(um, "expired", new Date(System.currentTimeMillis() - DAY)));
        um.add(newUser(um, "active", new Date(System.currentTimeMillis() + DAY)));
        um.add(newUser(um, "noexpiry", null));
        new DummyGlobalContext().setUserManager(um);
    }

    private static DummyUser newUser(NamedUserManager um, String name, Date expires) {
        DummyUser user = new DummyUser(name, um);
        user.setGroup(new DummyGroup("users", um));
        if (expires != null) {
            user.getKeyedMap().setObject(ExpiredUserData.EXPIRES, expires);
        }
        return user;
    }

    private CommandRequest runHook(String argument) {
        BaseFtpConnection conn = new BaseFtpConnection() {
        };
        CommandRequest request = new CommandRequest("USER", argument, new DirectoryHandle("/"), null, conn, new Properties());
        // The command manager allows a request before running its pre hooks
        request.setAllowed(true);
        return (CommandRequest) _hook.doUSERPreHook(request);
    }

    @Test
    public void expiredUserIsRefused() {
        CommandRequest request = runHook("expired");
        assertFalse(request.isAllowed());
        assertEquals(530, request.getDeniedResponse().getCode());
    }

    @Test
    public void expiredUserWithKillGhostsPrefixIsRefused() {
        CommandRequest request = runHook("!expired");
        assertFalse(request.isAllowed());
        assertEquals(530, request.getDeniedResponse().getCode());
    }

    @Test
    public void activeUserIsAllowedWithAndWithoutPrefix() {
        assertTrue(runHook("active").isAllowed());
        assertTrue(runHook("!active").isAllowed());
        assertTrue(runHook("noexpiry").isAllowed());
        assertTrue(runHook("!noexpiry").isAllowed());
    }

    @Test
    public void unknownUserIsLeftToUser() {
        // Not this hook's job: doUSER answers unknown users itself
        assertTrue(runHook("nobody").isAllowed());
        assertTrue(runHook("!nobody").isAllowed());
        assertTrue(runHook("!").isAllowed());
    }

    @Test
    public void killGhostsPrefixParsing() {
        assertTrue(LoginHandler.hasKillGhostsPrefix("!alice"));
        assertEquals("alice", LoginHandler.getLoginUsername("!alice"));
        assertFalse(LoginHandler.hasKillGhostsPrefix("alice"));
        assertEquals("alice", LoginHandler.getLoginUsername("alice"));
        // Only a single leading '!' is the prefix, as before
        assertTrue(LoginHandler.hasKillGhostsPrefix("!!alice"));
        assertEquals("!alice", LoginHandler.getLoginUsername("!!alice"));
        assertEquals("a!lice", LoginHandler.getLoginUsername("a!lice"));
        assertEquals("", LoginHandler.getLoginUsername("!"));
        assertFalse(LoginHandler.hasKillGhostsPrefix(""));
        assertFalse(LoginHandler.hasKillGhostsPrefix(null));
    }
}
