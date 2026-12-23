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
package org.drftpd.master.usermanager;

import org.drftpd.master.permissions.Permission;
import org.drftpd.master.tests.DummyGroup;
import org.drftpd.master.tests.DummyUser;
import org.drftpd.master.tests.DummyUserManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A user whose primary group file is missing or unreadable has a null primary group.
 * Group checks must not fail on it and must still see the secondary groups.
 */
public class MissingPrimaryGroupTest {

    private static class GroupMapUserManager extends DummyUserManager {
        private final Map<String, Group> _groupMap = new HashMap<>();

        void add(Group g) {
            _groupMap.put(g.getName(), g);
        }

        void remove(String name) {
            _groupMap.remove(name);
        }

        @Override
        public Group getGroupByNameUnchecked(String groupname) throws NoSuchGroupException {
            Group g = _groupMap.get(groupname);
            if (g == null) {
                throw new NoSuchGroupException(groupname);
            }
            return g;
        }
    }

    private GroupMapUserManager _um;
    private DummyGroup _secondary;
    private DummyUser _user;
    private DummyUser _other;

    @BeforeEach
    public void setUp() throws Exception {
        _um = new GroupMapUserManager();
        _secondary = new DummyGroup("secondary", _um);
        _um.add(_secondary);
        DummyGroup otherPrimary = new DummyGroup("otherprimary", _um);
        _um.add(otherPrimary);

        _user = new DummyUser("alice", _um);
        // Primary group whose group file is gone: not known by the user manager
        _user.setGroup(new DummyGroup("gone", _um));

        _other = new DummyUser("bob", _um);
        _other.setGroup(otherPrimary);
        _other.addSecondaryGroup(_secondary);
    }

    @Test
    public void primaryGroupIsNull() {
        assertNull(_user.getGroup());
    }

    @Test
    public void notGroupAdminWithMissingPrimaryGroup() {
        assertFalse(_um.isGroupAdmin(_user));
        assertFalse(_um.isGroupAdminOfUser(_user, _other));
        assertNull(_um.getGroupByGroupAdminOfUser(_user, _other));
    }

    @Test
    public void secondaryGroupAdminWithMissingPrimaryGroup() throws Exception {
        _user.addSecondaryGroup(_secondary);
        _secondary.addAdmin(_user);
        assertTrue(_um.isGroupAdmin(_user));
        assertTrue(_um.isGroupAdminOfUser(_user, _other));
        assertEquals(_secondary, _um.getGroupByGroupAdminOfUser(_user, _other));
    }

    @Test
    public void secondaryGroupsStillCountWithMissingPrimaryGroup() throws Exception {
        _user.addSecondaryGroup(_secondary);
        assertTrue(_user.isMemberOf("secondary"));
        // Membership uses the stored group name, the group file is not needed
        assertTrue(_user.isMemberOf("gone"));
        assertFalse(_user.isMemberOf("otherprimary"));
    }

    @Test
    public void deletedUserWithMissingPrimaryGroupIsStillDeleted() throws Exception {
        DummyGroup deleted = new DummyGroup("deleted", _um);
        _um.add(deleted);
        _user.setDeleted(true);
        assertTrue(_user.isDeleted());
    }

    @Test
    public void deletedUserIsStillDeletedWhenTheDeletedGroupFileIsMissing() throws Exception {
        DummyGroup deleted = new DummyGroup("deleted", _um);
        _um.add(deleted);
        _other.setDeleted(true);
        // The "deleted" group file becomes unavailable
        _um.remove("deleted");
        assertTrue(_other.isDeleted());
    }

    @Test
    public void denyRuleMatchesWhenTheSecondaryGroupFileIsMissing() throws Exception {
        DummyGroup banned = new DummyGroup("banned", _um);
        _um.add(banned);
        _other.addSecondaryGroup(banned);
        _um.remove("banned");
        assertTrue(_other.isMemberOf("banned"));
        assertFalse(new Permission("!=banned *").check(_other));
        assertTrue(new Permission("!=banned *").check(_user));
    }
}
