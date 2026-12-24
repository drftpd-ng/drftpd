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
package org.drftpd.master.glftpd;

import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.usermanager.AbstractUserManager;
import org.drftpd.master.usermanager.Group;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.encryptedjavabeans.EncryptedBeanUser;
import org.drftpd.master.usermanager.encryptedjavabeans.EncryptedBeanUserManager;
import org.drftpd.master.usermanager.javabeans.BeanUserManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GlftpdImporterTest {

    @TempDir
    Path dir;

    private File sub(String name) {
        File file = dir.resolve(name).toFile();
        assertTrue(file.mkdirs());
        return file;
    }

    private static class Encrypted extends EncryptedBeanUserManager {
        Encrypted(File users, File groups, int scheme) {
            super(users, groups);
            _passcrypt = scheme;
            _users = new HashMap<>();
            _groups = new HashMap<>();
        }

        @Override
        protected void readPasscrypt() {
        }
    }

    private AbstractUserManager encrypted(int scheme) {
        AbstractUserManager um = new Encrypted(sub("users"), sub("groups"), scheme);
        new DummyGlobalContext().setUserManager(um);
        return um;
    }

    private static List<String> importSample(AbstractUserManager um, boolean apply) throws Exception {
        return new GlftpdImporter(um, new Properties(), apply).run(GlftpdConverterTest.plan());
    }

    @Test
    void theDryRunChangesNothing() throws Exception {
        AbstractUserManager um = encrypted(EncryptedBeanUserManager.PASSCRYPT_ARGON2);
        List<String> report = importSample(um, false);
        assertTrue(report.contains("Would create 3 users and 6 groups"), report.toString());
        assertEquals(0, dir.resolve("users").toFile().list().length);
        assertEquals(0, dir.resolve("groups").toFile().list().length);
    }

    @Test
    void usersAndGroupsAreCreatedAndThePasswordsStillWork() throws Exception {
        AbstractUserManager um = encrypted(EncryptedBeanUserManager.PASSCRYPT_ARGON2);
        List<String> report = importSample(um, true);
        assertTrue(report.contains("Created 3 users and 6 groups"), report.toString());

        User alice = um.getUserByName("alice");
        assertEquals("STAFF", alice.getGroup().getName());
        assertTrue(alice.isAdmin());
        assertTrue(alice.isMemberOf("exempt"));
        assertTrue(um.getGroupByName("STAFF").isAdmin(alice));
        assertEquals(5000L * 1024, alice.getCredits());
        assertEquals(3f, alice.getKeyedMap().getObjectFloat(UserManagement.RATIO));
        assertEquals(10, um.getGroupByName("iND").getGroupSlots());
        assertEquals(2, um.getGroupByName("iND").getLeechSlots());
        assertEquals(3, alice.getHostMaskCollection().size());

        // the glftpd hash, turned into argon2 by the first login
        assertEquals(EncryptedBeanUserManager.PASSCRYPT_GLFTPD, ((EncryptedBeanUser) alice).getEncryption());
        assertFalse(alice.checkPassword("wrong"));
        assertTrue(alice.checkPassword("sample-password"));
        assertEquals(EncryptedBeanUserManager.PASSCRYPT_ARGON2, ((EncryptedBeanUser) alice).getEncryption());

        // no hash to take over: not the empty password
        assertFalse(um.getUserByName("carol").checkPassword(""));
        assertFalse(um.getUserByName("carol").checkPassword("@"));
    }

    @Test
    void theHashIsNotTakenOverWhereItWouldBecomeWeaker() throws Exception {
        for (int scheme : new int[]{EncryptedBeanUserManager.PASSCRYPT_NONE, EncryptedBeanUserManager.PASSCRYPT_SHA512}) {
            Path each = dir.resolve("s" + scheme);
            Files.createDirectories(each);
            AbstractUserManager um = new Encrypted(each.toFile(), each.toFile(), scheme);
            new DummyGlobalContext().setUserManager(um);
            List<String> report = new GlftpdImporter(um, new Properties(), false).run(GlftpdConverterTest.plan());
            assertTrue(report.stream().anyMatch(l -> l.startsWith("user alice") && l.contains("needs a new password")),
                    report.toString());
        }
    }

    @Test
    void aPlainUserManagerGetsNoHashAndNoEmptyPassword() throws Exception {
        AbstractUserManager um = new BeanUserManager(sub("users"), sub("groups")) {
            {
                _users = new HashMap<>();
                _groups = new HashMap<>();
            }
        };
        new DummyGlobalContext().setUserManager(um);
        importSample(um, true);
        assertFalse(um.getUserByName("alice").checkPassword(""));
        assertFalse(um.getUserByName("alice").checkPassword("sample-password"));
    }

    @Test
    void anExistingUserOrGroupIsNeverChanged() throws Exception {
        AbstractUserManager um = encrypted(EncryptedBeanUserManager.PASSCRYPT_ARGON2);
        Group staff = um.createGroup("STAFF");
        staff.setGroupSlots(7);
        staff.commit();
        User alice = um.createUser("alice");
        alice.setGroup(staff);
        alice.setPassword("mine");
        alice.setCredits(42);
        alice.commit();
        Group other = um.createGroup("IND");

        List<String> report = importSample(um, true);

        assertEquals(7, um.getGroupByName("STAFF").getGroupSlots());
        assertEquals(42, um.getUserByName("alice").getCredits());
        assertTrue(um.getUserByName("alice").checkPassword("mine"));
        assertEquals(0, um.getGroupByName("IND").getGroupSlots());
        assertTrue(report.stream().anyMatch(l -> l.startsWith("group STAFF: exists")), report.toString());
        assertTrue(report.stream().anyMatch(l -> l.startsWith("group iND: not created")), report.toString());
        // iND could not be made next to IND, so its user is in NoGroup
        assertEquals("NoGroup", um.getUserByName("bob").getGroup().getName());
        assertNotEquals("IND", um.getUserByName("bob").getGroup().getName());
        assertEquals(other.getName(), "IND");
    }
}
