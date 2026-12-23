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
package org.drftpd.request.master.hook;

import org.drftpd.master.usermanager.AbstractUser;
import org.drftpd.master.usermanager.AbstractUserManager;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.UserManager;
import org.drftpd.request.master.metadata.RequestUserData;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The post hook of SITE REQFILLED gives REQUESTSFILLED to the users set by the command.
 */
public class RequestPostHookCreditTest {

    private static final class TestUser extends AbstractUser {
        private final boolean _deleted;
        int commits;

        TestUser(String name, boolean deleted) {
            super(name);
            _deleted = deleted;
        }

        @Override
        public boolean isDeleted() {
            return _deleted;
        }

        @Override
        public void commit() {
            commits++;
        }

        @Override
        public boolean checkPassword(String password) {
            return false;
        }

        @Override
        public void purge() {
        }

        @Override
        public void rename(String username) {
        }

        @Override
        public void setPassword(String password) {
        }

        @Override
        public UserManager getUserManager() {
            return null;
        }

        @Override
        public AbstractUserManager getAbstractUserManager() {
            return null;
        }

        @Override
        public void writeToDisk() {
        }

        @Override
        public String descriptiveName() {
            return getName();
        }

        int filled() {
            return getKeyedMap().getObjectInteger(RequestUserData.REQUESTSFILLED);
        }
    }

    @Test
    public void everyNamedUserGetsOneAndDeletedOrUnknownUsersNothing() {
        Map<String, TestUser> users = new HashMap<>();
        users.put("alice", new TestUser("alice", false));
        users.put("bob", new TestUser("bob", false));
        users.put("gone", new TestUser("gone", true));
        List<String> done = RequestPostHook.creditFill(List.of("alice", "gone", "bob", "unknown", "alice"), users::get);
        assertEquals(List.of("alice", "bob"), done);
        assertEquals(1, users.get("alice").filled());
        assertEquals(1, users.get("alice").commits);
        assertEquals(1, users.get("bob").filled());
        assertEquals(0, users.get("gone").filled());
        assertEquals(0, users.get("gone").commits);
    }

    @Test
    public void runnerModeCreditsTheRunnerOnce() {
        TestUser runner = new TestUser("runner", false);
        runner.getKeyedMap().setObject(RequestUserData.REQUESTSFILLED, 4);
        RequestPostHook.creditFill(List.of("runner"), name -> name.equals("runner") ? (User) runner : null);
        assertEquals(5, runner.filled());
    }
}
