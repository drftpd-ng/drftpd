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

/**
 * A group admin may only act on members of a group they administer, never on a siteop,
 * and SITE CHANGE is refused to users that are neither siteop nor group admin.
 */
public class GroupAdminTargetTest {

    @TempDir
    File _root;

    private BeanUserManager _um;
    private BaseFtpConnection _conn;

    private Group _staff;
    private Group _other;
    private User _admin;
    private User _gadmin;
    private User _member;
    private User _outsider;

    @BeforeEach
    public void setUp() throws Exception {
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

        Group siteop = _um.createGroup("siteop");
        _staff = _um.createGroup("staff");
        _staff.setMinRatio(1F);
        _staff.setMaxRatio(5F);
        _staff.setLeechSlots(1);
        _staff.commit();
        _other = _um.createGroup("other");
        _other.setMinRatio(1F);
        _other.setMaxRatio(5F);
        _other.setLeechSlots(5);
        _other.commit();

        _admin = user("admin", siteop, null);
        _gadmin = user("gadmin", _staff, null);
        _staff.addAdmin(_gadmin);
        _staff.commit();
        _member = user("member", _staff, null);
        _outsider = user("outsider", _other, null);
    }

    private User user(String name, Group primary, Group secondary) throws Exception {
        User u = _um.createUser(name);
        u.setGroup(primary);
        if (secondary != null) {
            u.addSecondaryGroup(secondary);
        }
        u.setPassword("oldpass");
        u.getKeyedMap().setObject(UserManagement.RATIO, 3F);
        u.commit();
        return u;
    }

    /** A siteop whose primary group is the group admin's group */
    private User siteopMember() throws Exception {
        return user("sop", _staff, _um.getGroupByName("siteop"));
    }

    private CommandRequest req(String command, String args, String as) {
        return new CommandRequest("SITE " + command, args, new DirectoryHandle("/"), as, _conn, new Properties());
    }

    private CommandResponse change(String as, String args) throws Exception {
        return new UserManagementHandler().doSITE_CHANGEUSER(req("CHANGE", args, as));
    }

    private CommandResponse chpass(String as, String args) throws Exception {
        return new UserManagementHandler().doSITE_CHPASS(req("CHPASS", args, as));
    }

    private static float ratio(User u) {
        return u.getKeyedMap().getObjectFloat(UserManagement.RATIO);
    }

    // isGroupAdminOfUser

    @Test
    public void groupAdminOfMemberOnly() throws Exception {
        assertTrue(_um.isGroupAdminOfUser(_gadmin, _member));
        assertFalse(_um.isGroupAdminOfUser(_gadmin, _outsider));
        assertFalse(_um.isGroupAdminOfUser(_member, _gadmin));
    }

    @Test
    public void groupAdminIsNeverGroupAdminOfASiteop() throws Exception {
        User sop = siteopMember();
        assertFalse(_um.isGroupAdminOfUser(_gadmin, sop));
        assertNull(_um.getGroupByGroupAdminOfUser(_gadmin, sop));
    }

    // CHPASS

    @Test
    public void groupAdminChpassMember() throws Exception {
        assertEquals(200, chpass("gadmin", "member newpass").getCode());
        assertTrue(_member.checkPassword("newpass"));
    }

    /** A co-admin of the same group, or the admin of another group who is a member of this one, is out of reach */
    @Test
    public void groupAdminCannotTakeOverAnotherGroupAdmin() throws Exception {
        User coAdmin = user("coadmin", _staff, null);
        _staff.addAdmin(coAdmin);
        _staff.commit();
        User otherAdmin = user("otheradmin", _other, _staff);
        _other.addAdmin(otherAdmin);
        _other.commit();

        assertFalse(_um.isGroupAdminOfUser(_gadmin, coAdmin));
        assertFalse(_um.isGroupAdminOfUser(_gadmin, otherAdmin));
        assertEquals(530, chpass("gadmin", "coadmin newpass").getCode());
        assertTrue(coAdmin.checkPassword("oldpass"));
        assertEquals(530, chpass("gadmin", "otheradmin newpass").getCode());
        assertTrue(otherAdmin.checkPassword("oldpass"));
        assertEquals(530, change("gadmin", "coadmin ratio 0").getCode());
        assertEquals(3F, ratio(coAdmin));
    }

    @Test
    public void groupAdminIsStillGroupAdminOfThemselves() throws Exception {
        assertTrue(_um.isGroupAdminOfUser(_gadmin, _gadmin));
        assertEquals(200, change("gadmin", "gadmin ratio 2").getCode());
        assertEquals(2F, ratio(_gadmin));
    }

    @Test
    public void groupAdminChpassOutsiderDenied() throws Exception {
        assertEquals(530, chpass("gadmin", "outsider newpass").getCode());
        assertTrue(_outsider.checkPassword("oldpass"));
    }

    @Test
    public void groupAdminChpassSiteopMemberDenied() throws Exception {
        User sop = siteopMember();
        assertEquals(530, chpass("gadmin", "sop newpass").getCode());
        assertTrue(sop.checkPassword("oldpass"));
    }

    @Test
    public void siteopChpassAnyone() throws Exception {
        User sop = siteopMember();
        assertEquals(200, chpass("admin", "sop newpass").getCode());
        assertTrue(sop.checkPassword("newpass"));
        assertEquals(200, chpass("admin", "outsider newpass").getCode());
        assertTrue(_outsider.checkPassword("newpass"));
    }

    // CHANGE ratio by a group admin

    @Test
    public void groupAdminChangeRatioOfMember() throws Exception {
        assertEquals(200, change("gadmin", "member ratio 2").getCode());
        assertEquals(2F, ratio(_member));
        // leech slot of the group
        assertEquals(200, change("gadmin", "member ratio 0").getCode());
        assertEquals(0F, ratio(_member));
    }

    @Test
    public void groupAdminRatioOutOfGroupLimitsRefused() throws Exception {
        assertEquals(452, change("gadmin", "member ratio 9").getCode());
        assertEquals(3F, ratio(_member));
    }

    @Test
    public void groupAdminChangeRatioOfOutsiderDenied() throws Exception {
        assertEquals(530, change("gadmin", "outsider ratio 2").getCode());
        assertEquals(530, change("gadmin", "outsider ratio 0").getCode());
        assertEquals(3F, ratio(_outsider));
    }

    @Test
    public void groupAdminChangeRatioOfSiteopMemberDenied() throws Exception {
        User sop = siteopMember();
        assertEquals(530, change("gadmin", "sop ratio 0").getCode());
        assertEquals(530, change("gadmin", "sop ratio 2").getCode());
        assertEquals(3F, ratio(sop));
    }

    @Test
    public void groupAdminAllUsersBatchChangesNobody() throws Exception {
        assertEquals(530, change("gadmin", "* ratio 2").getCode());
        assertEquals(3F, ratio(_member));
        assertEquals(3F, ratio(_gadmin));
        assertEquals(3F, ratio(_outsider));
        assertEquals(3F, ratio(_admin));
    }

    @Test
    public void groupAdminGroupBatchWithASiteopChangesNobody() throws Exception {
        User sop = siteopMember();
        assertEquals(530, change("gadmin", "=staff ratio 2").getCode());
        assertEquals(3F, ratio(_member));
        assertEquals(3F, ratio(_gadmin));
        assertEquals(3F, ratio(sop));
    }

    @Test
    public void groupAdminOtherGroupBatchDenied() throws Exception {
        assertEquals(530, change("gadmin", "=other ratio 2").getCode());
        assertEquals(3F, ratio(_outsider));
    }

    @Test
    public void groupAdminOwnGroupBatch() throws Exception {
        assertEquals(200, change("gadmin", "=staff ratio 2").getCode());
        assertEquals(2F, ratio(_member));
        assertEquals(2F, ratio(_gadmin));
    }

    @Test
    public void groupAdminLeechBatchOverSlotsChangesNobody() throws Exception {
        // one leech slot, two members to set to 0
        assertEquals(452, change("gadmin", "=staff ratio 0").getCode());
        assertEquals(3F, ratio(_member));
        assertEquals(3F, ratio(_gadmin));
    }

    @Test
    public void groupAdminOfTwoGroupsUsesTheTargetsGroup() throws Exception {
        _other.addAdmin(_gadmin);
        _other.commit();
        _gadmin.addSecondaryGroup(_other);
        _gadmin.commit();
        // other allows 5 leech slots, staff only 1 (taken)
        _member.getKeyedMap().setObject(UserManagement.RATIO, 0F);
        assertEquals(200, change("gadmin", "outsider ratio 0").getCode());
        assertEquals(0F, ratio(_outsider));
        assertEquals(452, change("gadmin", "gadmin ratio 0").getCode());
    }

    @Test
    public void groupAdminCannotChangeOtherFields() throws Exception {
        assertEquals(530, change("gadmin", "member credits 100").getCode());
        assertEquals(0L, _member.getCredits());
    }

    // CHANGE by a user that is neither siteop nor group admin

    @Test
    public void plainUserChangeDenied() throws Exception {
        assertEquals(530, change("outsider", "member credits 100").getCode());
        assertEquals(530, change("outsider", "outsider comment hello").getCode());
        assertEquals(530, change("outsider", "member ratio 0").getCode());
        assertEquals(0L, _member.getCredits());
        assertEquals(3F, ratio(_member));
    }

    // Ratio values

    @Test
    public void nanOrInfiniteRatioRefused() throws Exception {
        assertEquals(501, change("admin", "member ratio NaN").getCode());
        assertEquals(501, change("admin", "member ratio Infinity").getCode());
        assertEquals(501, change("admin", "member ratio -Infinity").getCode());
        assertEquals(501, change("gadmin", "member ratio NaN").getCode());
        assertEquals(3F, ratio(_member));
    }

    // Siteop unchanged

    @Test
    public void siteopChangesAnyone() throws Exception {
        User sop = siteopMember();
        assertEquals(200, change("admin", "outsider ratio 0").getCode());
        assertEquals(0F, ratio(_outsider));
        assertEquals(200, change("admin", "sop ratio 9").getCode());
        assertEquals(9F, ratio(sop));
        assertEquals(200, change("admin", "* ratio 7").getCode());
        assertEquals(7F, ratio(_member));
        assertEquals(7F, ratio(_admin));
        assertEquals(200, change("admin", "member credits 100").getCode());
        assertEquals(100L, _member.getCredits());
    }
}
