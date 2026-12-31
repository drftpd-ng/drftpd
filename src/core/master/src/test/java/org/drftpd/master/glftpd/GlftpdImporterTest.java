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
import org.drftpd.master.usermanager.javabeans.BeanUser;
import org.drftpd.master.usermanager.javabeans.BeanUserManager;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.lang.ref.SoftReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
        return new GlftpdImporter(um, new Properties(), PermissionGroups.Rights.NONE, apply).run(GlftpdConverterTest.plan());
    }

    private static GlftpdPlan planOf(String masks, Path dir) throws Exception {
        Files.createDirectories(dir.resolve("etc"));
        Files.createDirectories(dir.resolve("ftp-data/users"));
        Files.writeString(dir.resolve("glftpd.conf"), "");
        Files.writeString(dir.resolve("etc/passwd"), "carl:*:1:100:01-01-01:/site:x\n");
        Files.writeString(dir.resolve("ftp-data/users/carl"), "FLAGS 3\nGROUP STAFF 0\n" + masks);
        return GlftpdConverter.convert(GlftpdSite.load(dir.resolve("glftpd.conf"), dir));
    }

    @Test
    void theSameMaskWrittenTwiceIsOneMask() throws Exception {
        AbstractUserManager um = encrypted(EncryptedBeanUserManager.PASSCRYPT_ARGON2);
        List<String> report = new GlftpdImporter(um, new Properties(), PermissionGroups.Rights.NONE, true)
                .run(planOf("IP 1.2.3.4\nIP *@1.2.3.4\n", dir.resolve("glftpd")));
        assertTrue(report.contains("Created 1 users and 1 groups"), report.toString());
        assertEquals(1, um.getUserByName("carl").getHostMaskCollection().size());
        assertFalse(um.getUserByName("carl").checkPassword(""));
    }

    @Test
    void aFailedUserLeavesNothingOnDisk() throws Exception {
        List<String> saved = new ArrayList<>();
        AbstractUserManager um = new BeanUserManager(sub("users"), sub("groups")) {
            {
                _users = new HashMap<>();
                _groups = new HashMap<>();
            }

            @Override
            protected User createUserImpl(String username) {
                BeanUser user = new BeanUser(this, username) {
                    @Override
                    public void writeToDisk() throws IOException {
                        saved.add(getPassword());
                        super.writeToDisk();
                    }

                    @Override
                    public void addIPMask(String mask) {
                        throw new IllegalStateException("a step which fails");
                    }
                };
                _users.put(username, new SoftReference<>(user));
                return user;
            }
        };
        new DummyGlobalContext().setUserManager(um);
        List<String> report = new GlftpdImporter(um, new Properties(), PermissionGroups.Rights.NONE, true)
                .run(planOf("IP *@1.2.3.4\n", dir.resolve("glftpd")));
        assertTrue(report.stream().anyMatch(l -> l.startsWith("user carl: FAILED")), report.toString());
        assertEquals(List.of(), saved);
        assertFalse(dir.resolve("users/carl.json").toFile().exists());
        assertFalse(um.getAllUsers().stream().anyMatch(u -> u.getName().equals("carl")));
    }

    @Test
    void aGroupWithRightsIsNeitherCreatedNorFilled() throws Exception {
        AbstractUserManager um = encrypted(EncryptedBeanUserManager.PASSCRYPT_ARGON2);
        um.createGroup("VIP");
        Path config = Files.createDirectories(dir.resolve("config/commands"));
        Files.writeString(config.resolve("x.conf"), "perms =siteop =staff\nhelp.specific [=iND]\n");
        Files.writeString(config.resolve("y.conf.dist"), "1.perms=!=vip *\n");
        Files.writeString(config.resolve("z.conf"), "# perms =exempt\n");
        Files.writeString(config.resolve("z.conf.dist"), "perms =nogroup\n");
        Files.writeString(dir.resolve("config/perms.conf.dist"), "upload * *\n");
        PermissionGroups.Rights rights = PermissionGroups.read(dir.resolve("config"));
        assertEquals(Set.of("siteop", "staff", "vip"), rights.groups().keySet());

        List<String> report = new GlftpdImporter(um, new Properties(), rights, true).run(GlftpdConverterTest.plan());
        assertTrue(report.stream().anyMatch(l -> l.startsWith("group STAFF: not created") && l.contains("commands/x.conf")),
                report.toString());
        User alice = um.getUserByName("alice");
        assertEquals("NoGroup", alice.getGroup().getName());
        assertFalse(alice.isMemberOf("STAFF"));
        assertFalse(alice.isMemberOf("VIP"));
        assertTrue(alice.isAdmin(), "siteop comes from the flag");
        assertFalse(dir.resolve("groups/STAFF.json").toFile().exists());
    }

    @Test
    void aUserNamedByAPermissionIsLeftOut() throws Exception {
        AbstractUserManager um = encrypted(EncryptedBeanUserManager.PASSCRYPT_ARGON2);
        Path config = Files.createDirectories(dir.resolve("config/commands/ftp"));
        Files.writeString(config.resolve("x.conf"), "perms =siteop -alice\nhelp.specific -bob\n");
        // "!-bob" exempts bob from a rule which denies; a name is compared as DrFTPD does, with its case
        Files.writeString(dir.resolve("config/perms.conf"), "denydownload /private/* !-bob -Carol *\n# -carol\n");
        PermissionGroups.Rights rights = PermissionGroups.read(dir.resolve("config"));

        for (boolean apply : new boolean[]{false, true}) {
            List<String> report = new GlftpdImporter(um, new Properties(), rights, apply)
                    .run(GlftpdConverterTest.plan());
            assertTrue(report.stream().anyMatch(l -> l.startsWith("user alice: not created")
                    && l.contains("commands/ftp/x.conf")), report.toString());
            assertTrue(report.stream().anyMatch(l -> l.startsWith("user bob: not created")
                    && l.contains("perms.conf")), report.toString());
            assertTrue(report.stream().anyMatch(l -> l.startsWith(apply ? "Created 1 users" : "Would create 1 users")),
                    report.toString());
        }
        assertFalse(dir.resolve("users/alice.json").toFile().exists());
        assertFalse(dir.resolve("users/bob.json").toFile().exists());
        assertTrue(dir.resolve("users/carol.json").toFile().exists());
    }

    /* the files of plugins are read with Properties, which knows more ways to write the same */
    @Test
    void everySpellingOfAPropertiesFileIsRead() throws Exception {
        Files.writeString(Files.createDirectories(dir.resolve("config/commands/ftp")).resolve("x.conf"), "perms *\n");
        Files.writeString(dir.resolve("config/perms.conf"), "upload * *\n");
        Files.writeString(Files.createDirectories(dir.resolve("config/plugins")).resolve("p.conf"), String.join("\n",
                "1.perms:-bob",
                "2.perms:=colon",
                "3.perms=\\=escaped",
                "4.perms=* =con\\",
                "    tinued",
                "5.perms=\\u003dunicode",
                "6.perms=\\u002dcarol",
                "7.perms:!\\-dave",
                "8.perms \\!=spaced",
                "# 9.perms:-erin",
                ""));
        PermissionGroups.Rights rights = PermissionGroups.read(dir.resolve("config"));

        assertTrue(rights.groups().keySet().containsAll(Set.of("colon", "escaped", "continued", "unicode", "spaced")),
                rights.groups().toString());
        assertTrue(rights.users().keySet().containsAll(Set.of("bob", "carol", "dave")), rights.users().toString());
        assertFalse(rights.users().containsKey("erin"), rights.users().toString());
    }

    /* Windows only lets some accounts make symbolic links */
    private static void link(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target.toAbsolutePath());
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.abort("no symbolic links here: " + e);
        }
    }

    @Test
    void linkedDirectoriesAreRead() throws Exception {
        Path commands = Files.createDirectories(dir.resolve("elsewhere/commands/ftp"));
        Files.writeString(commands.resolve("x.conf"), "perms =staff\n");
        Path plugins = Files.createDirectories(dir.resolve("elsewhere/plugins"));
        Files.writeString(plugins.resolve("p.conf"), "perms =vip\n");
        Path real = Files.createDirectories(dir.resolve("real"));
        Files.writeString(real.resolve("perms.conf"), "upload * =ind\n");
        link(real.resolve("commands"), dir.resolve("elsewhere/commands"));
        link(real.resolve("plugins"), plugins);
        link(real.resolve("again"), real); // a loop
        link(dir.resolve("config"), real);

        assertEquals(Set.of("staff", "vip", "ind"),
                PermissionGroups.read(dir.resolve("config")).groups().keySet());
    }

    @Test
    void aConfigurationWithoutPermissionsOrCommandsIsRefused() throws Exception {
        Path config = Files.createDirectories(dir.resolve("config/commands/ftp"));
        assertThrows(IOException.class, () -> PermissionGroups.read(dir.resolve("config")));
        Files.writeString(config.resolve("x.conf"), "perms *\n");
        assertThrows(IOException.class, () -> PermissionGroups.read(dir.resolve("config")));
        Files.writeString(dir.resolve("config/perms.conf"), "upload * *\n");
        PermissionGroups.read(dir.resolve("config"));
        Files.delete(config.resolve("x.conf"));
        assertThrows(IOException.class, () -> PermissionGroups.read(dir.resolve("config")));
    }

    @Test
    void aSecondRunTellsAboutAMissingGroupAdmin() throws Exception {
        AbstractUserManager um = encrypted(EncryptedBeanUserManager.PASSCRYPT_ARGON2);
        importSample(um, true);
        um.getGroupByName("STAFF").removeAdmin(um.getUserByName("alice"));
        List<String> report = importSample(um, true);
        assertTrue(report.stream().anyMatch(l -> l.contains("SITE CHANGEGROUPADMIN STAFF alice")), report.toString());
        assertFalse(um.getGroupByName("STAFF").isAdmin(um.getUserByName("alice")));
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
            List<String> report = new GlftpdImporter(um, new Properties(), PermissionGroups.Rights.NONE, false).run(GlftpdConverterTest.plan());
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
