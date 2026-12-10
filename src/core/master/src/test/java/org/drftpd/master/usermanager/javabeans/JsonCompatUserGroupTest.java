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

import org.drftpd.common.util.HostMask;
import org.drftpd.master.commands.nuke.metadata.NukeUserData;
import org.drftpd.master.commands.usermanagement.GroupManagement;
import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.master.usermanager.encryptedjavabeans.EncryptedBeanUser;
import org.drftpd.master.usermanager.encryptedjavabeans.EncryptedBeanUserManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static org.drftpd.master.tests.JsonCompat.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Users and groups as written by DrFTPD 4.x (json-compat fixtures), read through {@link BeanUserManager}.
 */
public class JsonCompatUserGroupTest {

    @TempDir
    File _root;

    private static class Manager extends BeanUserManager {
        Manager(File users, File groups) {
            super(users, groups);
        }
    }

    /** The user manager of a default install: it only works on userdata/users/javabeans */
    private static class EncryptedManager extends EncryptedBeanUserManager {
        @Override
        protected void readPasscrypt() {
            _passcrypt = PASSCRYPT_BCRYPT;
        }
    }

    private final List<File> _copied = new ArrayList<>();

    @AfterEach
    public void tearDown() throws Exception {
        for (File f : _copied) {
            Files.deleteIfExists(f.toPath());
        }
    }

    private BeanUserManager encryptedManager(String fixture) throws Exception {
        EncryptedManager um = new EncryptedManager();
        File file = um.getUserFile(fixture.substring(fixture.lastIndexOf('/') + 1, fixture.length() - 5));
        Files.createDirectories(file.toPath().getParent());
        Files.copy(fixture("users/" + fixture), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        _copied.add(file);
        return um;
    }

    private Manager manager(String kind) throws Exception {
        File users = new File(_root, "users");
        File groups = new File(_root, "groups");
        copyTree(fixture("users/" + kind), users.toPath());
        copyTree(fixture("groups/" + kind), groups.toPath());
        return new Manager(users, groups);
    }

    /** Reads the user, writes it back with the production writer and reads it again */
    private BeanUser readAndRoundTrip(BeanUserManager um, String name) throws Exception {
        File file = um.getUserFile(name);
        BeanUser user = (BeanUser) um.loadUser(name);
        assertFinalTransientFieldsSet(user);
        user.writeToDisk();
        assertTrue(file.isFile());
        BeanUser again = (BeanUser) um.loadUser(name);
        assertSameState(user, again);
        return user;
    }

    private BeanGroup readAndRoundTripGroup(Manager um, String name) throws Exception {
        BeanGroup group = (BeanGroup) um.loadGroup(name);
        assertFinalTransientFieldsSet(group);
        group.writeToDisk();
        BeanGroup again = (BeanGroup) um.loadGroup(name);
        assertSameState(group, again);
        return group;
    }

    private static HostMask mask(BeanUser u, int i) {
        return u.getHostMaskCollection().get(i);
    }

    @Test
    public void generatedEncryptedUser() throws Exception {
        BeanUser user = readAndRoundTrip(encryptedManager("generated/compatuser.json"), "compatuser");
        assertInstanceOf(EncryptedBeanUser.class, user);
        assertEquals("compatuser", user.getName());
        assertEquals(EncryptedBeanUserManager.PASSCRYPT_BCRYPT, ((EncryptedBeanUser) user).getEncryption());
        assertEquals("$2a$12$DUMMYDUMMYDUMMYDUMMYDUMMYDUMMYDUMMYDUMMYDUMMYDUMMYDUM", user.getPassword());
        assertEquals(123456789012L, user.getCredits());
        assertEquals(300, user.getIdleTime());
        assertEquals(1700000000000L, user.getLastReset());
        assertEquals("compatgroup", field(user, "_group"));
        assertEquals(List.of("siteop", "friends"), field(user, "_groups"));
        assertEquals(3, user.getHostMaskCollection().size());
        assertEquals("*", field(mask(user, 0), "_identMask"));
        assertEquals("127.0.0.1", field(mask(user, 0), "_hostMask"));
        assertEquals("ident", field(mask(user, 1), "_identMask"));
        assertEquals("10.0.*", field(mask(user, 1), "_hostMask"));
        assertEquals("0:0:0:0:0:0:0:1", field(mask(user, 2), "_hostMask"));

        var data = user.getKeyedMap();
        assertEquals(13, data.size());
        assertTyped(3.5F, data.get(UserManagement.RATIO));
        assertTyped(new Date(1600000000000L), data.get(UserManagement.CREATED));
        assertTyped(new Date(1700000000123L), data.get(UserManagement.LASTSEEN));
        assertTyped("compat tagline \u00e9\u00e8 \"q\"", data.get(UserManagement.TAGLINE));
        assertTyped("", data.get(UserManagement.COMMENT));
        assertTyped(3, data.get(UserManagement.MAXLOGINS));
        assertTyped(0, data.get(UserManagement.MAXSIMUP));
        assertTyped(5368709120L, data.get(UserManagement.WKLYALLOTMENT));
        assertTyped(0L, data.get(UserManagement.MONTHLYALLOTMENT));
        assertTyped(true, data.get(UserManagement.DEBUG));
        assertTyped(2, data.get(NukeUserData.NUKED));
        assertTyped(3000000000L, data.get(NukeUserData.NUKEDBYTES));
        assertTyped(1700000000999L, data.get(NukeUserData.LASTNUKED));
        // the typed getters used by the commands
        assertEquals(3, user.getKeyedMap().getObjectInteger(UserManagement.MAXLOGINS));
        assertEquals(3.5F, user.getKeyedMap().getObjectFloat(UserManagement.RATIO));
        assertEquals(5368709120L, user.getKeyedMap().getObjectLong(UserManagement.WKLYALLOTMENT));

        assertArrayEquals(new long[]{1099511627776L, 0, 0, 1024}, (long[]) field(user, "_uploadedBytes"));
        assertArrayEquals(new long[]{2199023255552L, 0, 0, 0}, (long[]) field(user, "_downloadedBytes"));
        assertArrayEquals(new int[]{42, 0, 0, 0}, (int[]) field(user, "_uploadedFiles"));
        assertArrayEquals(new long[]{123456, 0, 0, 0}, (long[]) field(user, "_downloadedMilliSeconds"));
    }

    @Test
    public void generatedBeanUser() throws Exception {
        Manager um = manager("generated");
        BeanUser user = readAndRoundTrip(um, "compatbeanuser");
        assertEquals(BeanUser.class, user.getClass());
        assertEquals("compatbeanuser", user.getName());
        assertEquals("DUMMYPLAINPASSWORDHASH", user.getPassword());
        assertEquals(-5L, user.getCredits());
        assertEquals("*@192.168.*", mask(user, 0).getMask());
        assertTyped(0F, user.getKeyedMap().get(UserManagement.RATIO));
        assertTyped(new Date(0L), user.getKeyedMap().get(UserManagement.BANTIME));
        assertTyped("none", user.getKeyedMap().get(UserManagement.BANREASON));
    }

    @Test
    public void generatedGroup() throws Exception {
        Manager um = manager("generated");
        BeanGroup group = readAndRoundTripGroup(um, "compatgroup");
        assertEquals("compatgroup", group.getName());
        assertEquals(List.of("compatuser", "compatbeanuser"), field(group, "_admins"));
        assertTyped(10, group.getKeyedMap().get(GroupManagement.GROUPSLOTS));
        assertTyped(2, group.getKeyedMap().get(GroupManagement.LEECHSLOTS));
        assertTyped(1.5F, group.getKeyedMap().get(GroupManagement.MINRATIO));
        assertTyped(6F, group.getKeyedMap().get(GroupManagement.MAXRATIO));
        assertTyped(new Date(1650000000000L), group.getKeyedMap().get(GroupManagement.CREATED));
        assertEquals(10, group.getGroupSlots());
        assertEquals(1.5F, group.getMinRatio());
    }

    /** A real user of the test bed, only the password hash replaced */
    @Test
    public void bedUserWithOnlyCoreData() throws Exception {
        BeanUser user = readAndRoundTrip(encryptedManager("bed/pcz1.json"), "pcz1");
        assertInstanceOf(EncryptedBeanUser.class, user);
        assertEquals("pcz1", user.getName());
        assertEquals(7, ((EncryptedBeanUser) user).getEncryption());
        assertEquals("testers", field(user, "_group"));
        assertEquals(12, user.getKeyedMap().size());
        assertTyped(3.0F, user.getKeyedMap().get(UserManagement.RATIO));
        assertTyped(2, user.getKeyedMap().get(UserManagement.MAXLOGINS));
        assertTyped("No tagline set.", user.getKeyedMap().get(UserManagement.TAGLINE));
        assertTyped(new Date(1795368321166L), user.getKeyedMap().get(UserManagement.CREATED));
    }

    /**
     * A real user of the test bed with data of the request and statistics plugins, which are not on this classpath:
     * it must still load, with the data of the core (a site that removed a plugin keeps its users).
     */
    @Test
    public void bedUserWithDataOfMissingPlugins() throws Exception {
        BeanUserManager um = encryptedManager("bed/drftpd.json");
        BeanUser user = (BeanUser) um.loadUser("drftpd");
        assertInstanceOf(EncryptedBeanUser.class, user);
        assertEquals("drftpd", user.getName());
        assertEquals("drftpd", field(user, "_group"));
        assertEquals(List.of("siteop"), field(user, "_groups"));
        assertEquals(2, user.getHostMaskCollection().size());
        assertEquals(19, user.getKeyedMap().size());
        assertTyped("drftpd", user.getKeyedMap().get(UserManagement.TAGLINE));
        assertTyped("Auto-Generated", user.getKeyedMap().get(UserManagement.COMMENT));
        assertTyped(0F, user.getKeyedMap().get(UserManagement.RATIO));
        assertTyped(0, user.getKeyedMap().get(UserManagement.MAXLOGINS));
        assertTyped(new Date(1795851180377L), user.getKeyedMap().get(UserManagement.CREATED));
        assertTyped(1, user.getKeyedMap().get(NukeUserData.NUKED));
        assertTyped(1796911399192L, user.getKeyedMap().get(NukeUserData.LASTNUKED));
    }

    @Test
    public void bedGroups() throws Exception {
        Manager um = manager("bed");
        BeanGroup siteop = readAndRoundTripGroup(um, "siteop");
        assertEquals("siteop", siteop.getName());
        assertEquals(List.of(), field(siteop, "_admins"));
        assertTyped(0, siteop.getKeyedMap().get(GroupManagement.LEECHSLOTS));
        assertTyped(new Date(1795851180378L), siteop.getKeyedMap().get(GroupManagement.CREATED));
        BeanGroup drftpd = readAndRoundTripGroup(um, "drftpd");
        assertEquals("drftpd", drftpd.getName());
    }
}
