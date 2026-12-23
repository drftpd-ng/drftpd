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

import org.drftpd.master.usermanager.*;
import org.drftpd.slave.exceptions.FileExistsException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Names given to new or renamed users and groups, with the files written in a temporary directory.
 */
public class BeanUserManagerNameTest {

    @TempDir
    File _root;

    private File _users;
    private File _groups;
    private TestManager _um;

    private static class TestManager extends BeanUserManager {
        TestManager(File users, File groups) {
            super(users, groups);
            _users = new HashMap<>();
            _groups = new HashMap<>();
        }

        void renameUserTo(User user, String name) throws Exception {
            user.rename(name);
        }

        /** Like init(): the names come from the file names, without any check */
        void loadNames() {
            for (String f : java.util.Objects.requireNonNull(getUserpathFile().list())) {
                _users.put(f.substring(0, f.lastIndexOf('.')), null);
            }
            for (String f : java.util.Objects.requireNonNull(getGrouppathFile().list())) {
                _groups.put(f.substring(0, f.lastIndexOf('.')), null);
            }
        }
    }

    @BeforeEach
    public void setUp() {
        _users = new File(_root, "userdata/users/javabeans");
        _groups = new File(_root, "userdata/groups/javabeans");
        assertTrue(_users.mkdirs());
        assertTrue(_groups.mkdirs());
        _um = new TestManager(_users, _groups);
    }

    private List<String> allFiles() throws IOException {
        try (Stream<java.nio.file.Path> s = Files.walk(_root.toPath())) {
            return s.filter(Files::isRegularFile).map(p -> _root.toPath().relativize(p).toString().replace('\\', '/'))
                    .sorted().collect(Collectors.toList());
        }
    }

    private User newUser(String name) throws Exception {
        Group g;
        try {
            g = _um.getGroupByName("users");
        } catch (NoSuchGroupException e) {
            g = _um.createGroup("users");
        }
        User u = _um.createUser(name);
        u.setGroup(g);
        u.setPassword("pass-" + name);
        u.commit();
        return u;
    }

    @Test
    public void testOrdinaryNamesAreSaved() throws Exception {
        newUser("bob");
        newUser("a.b-c_9");
        _um.createGroup("A-Team");
        assertEquals(List.of(
                "userdata/groups/javabeans/A-Team.json",
                "userdata/groups/javabeans/users.json",
                "userdata/users/javabeans/a.b-c_9.json",
                "userdata/users/javabeans/bob.json"), allFiles());
    }

    @Test
    public void testTraversalWritesNothingOutside() throws Exception {
        _um.createGroup("users");
        List<String> before = allFiles();
        for (String name : new String[]{"../x", "../../x", "../../groups/javabeans/users", "a/../../x", "..\\x"}) {
            assertThrows(IllegalArgumentException.class, () -> _um.createUser(name), name);
            assertThrows(IllegalArgumentException.class, () -> _um.createGroup(name), name);
        }
        assertEquals(before, allFiles());
        assertFalse(new File(_users.getParentFile(), "x.json").exists());
        assertThrows(NoSuchUserException.class, () -> _um.getUserByNameUnchecked("../x"));
    }

    @Test
    public void testCaseVariantOfUserRefused() throws Exception {
        User bob = newUser("bob");
        FileExistsException e = assertThrows(FileExistsException.class, () -> _um.createUser("BOB"));
        assertTrue(e.getMessage().contains("bob"), e.getMessage());
        assertThrows(FileExistsException.class, () -> _um.createUser("bob"));
        // bob's file was not replaced
        assertSame(bob, _um.getUserByName("bob"));
        assertTrue(new File(_users, "bob.json").isFile());
        assertEquals(List.of("bob.json"), List.of(_users.list()));
        assertThrows(NoSuchUserException.class, () -> _um.getUserByNameUnchecked("BOB"));
    }

    @Test
    public void testCaseVariantOfGroupRefused() throws Exception {
        _um.createGroup("Siteop");
        assertThrows(FileExistsException.class, () -> _um.createGroup("SITEOP"));
        assertThrows(FileExistsException.class, () -> _um.createGroup("siteop"));
        assertEquals(List.of("Siteop.json"), List.of(_groups.list()));
    }

    @Test
    public void testRenameUserCase() throws Exception {
        User alice = newUser("alice");
        User bob = newUser("bob");
        assertThrows(UserExistsException.class, () -> _um.renameUserTo(alice, "Bob"));
        assertThrows(UserExistsException.class, () -> _um.renameUserTo(alice, "bob"));
        assertEquals("alice", alice.getName());
        assertSame(alice, _um.getUserByName("alice"));

        _um.renameUserTo(bob, "Bob");
        assertEquals("Bob", bob.getName());
        assertSame(bob, _um.getUserByName("Bob"));
        assertThrows(NoSuchUserException.class, () -> _um.getUserByNameUnchecked("bob"));
        assertTrue(new File(_users, "Bob.json").isFile());
        // the file name has the new case (on a case-insensitive file system too)
        List<String> names = List.of(_users.list());
        assertTrue(names.contains("Bob.json"), names.toString());
        assertFalse(names.contains("bob.json"), names.toString());
    }

    @Test
    public void testRenameToInvalidNameRefusedBeforeAnyChange() throws Exception {
        User alice = newUser("alice");
        assertThrows(IllegalArgumentException.class, () -> _um.renameUserTo(alice, "../x"));
        assertEquals("alice", alice.getName());
        assertSame(alice, _um.getUserByName("alice"));
        assertTrue(new File(_users, "alice.json").isFile());
    }

    @Test
    public void testRenameGroupCase() throws Exception {
        Group a = _um.createGroup("alpha");
        Group b = _um.createGroup("beta");
        assertThrows(GroupExistsException.class, () -> a.rename("BETA"));
        assertThrows(IllegalArgumentException.class, () -> a.rename("a/b"));
        assertEquals("alpha", a.getName());
        b.rename("Beta");
        assertEquals("Beta", b.getName());
        assertTrue(List.of(_groups.list()).contains("Beta.json"));
        assertFalse(List.of(_groups.list()).contains("beta.json"));
    }

    @Test
    public void testFileInRefusesOtherDirectories() throws Exception {
        assertEquals(new File(_users, "bob.json"), BeanUserManager.fileIn(_users, "bob"));
        assertEquals(new File(_users, "a b!.json"), BeanUserManager.fileIn(_users, "a b!"));
        for (String name : new String[]{"../x", "../../x", "a/b", "a/../b", "/x"}) {
            assertThrows(IllegalArgumentException.class, () -> BeanUserManager.fileIn(_users, name), name);
        }
        if (File.separatorChar == '\\') {
            assertThrows(IllegalArgumentException.class, () -> BeanUserManager.fileIn(_users, "..\\x"));
            assertThrows(IllegalArgumentException.class, () -> BeanUserManager.fileIn(_users, "tb:x"));
        }
        assertThrows(IllegalArgumentException.class, () -> _um.getUserFile("../x"));
        assertThrows(IllegalArgumentException.class, () -> _um.getGroupFile("../../users/javabeans/bob"));
    }

    @Test
    public void testExistingOddNameStillLoadsAndPurges() throws Exception {
        // A name the validator refuses, saved by an older version: it must still load, save and purge
        newUser("legacy");
        String odd = "Old Name!";
        File legacy = new File(_users, "legacy.json");
        String json = Files.readString(legacy.toPath()).replace("\"legacy\"", "\"" + odd + "\"");
        Files.writeString(new File(_users, odd + ".json").toPath(), json);
        assertTrue(legacy.delete());
        TestManager um2 = new TestManager(_users, _groups);
        um2.loadNames();
        User oddUser = um2.getUserByName(odd);
        assertEquals(odd, oddUser.getName());
        oddUser.setPassword("changed");
        oddUser.commit();
        assertTrue(Files.readString(new File(_users, odd + ".json").toPath()).contains("changed"));
        oddUser.purge();
        assertFalse(new File(_users, odd + ".json").exists());
    }

    @Test
    public void testDeletedNotPurgedRefused() throws Exception {
        _um.createGroup("deleted");
        User carol = newUser("carol");
        carol.setDeleted(true);
        carol.commit();
        assertTrue(carol.isDeleted());
        assertThrows(NoSuchUserException.class, () -> _um.getUserByName("carol"));

        FileExistsException e = assertThrows(FileExistsException.class, () -> _um.createUser("carol"));
        assertTrue(e.getMessage().contains("purge"), e.getMessage());
        assertSame(carol, _um.getUserByNameIncludeDeleted("carol"));
        assertTrue(carol.checkPassword("pass-carol"));

        carol.purge();
        assertFalse(new File(_users, "carol.json").exists());
        newUser("carol");
        assertTrue(new File(_users, "carol.json").isFile());
    }

    @Test
    public void testUnsavedUserIsDropped() throws Exception {
        _um.createGroup("users");
        // Make the users directory unusable: a plain file in its place
        File users2 = new File(_root, "notadir");
        Files.writeString(users2.toPath(), "x");
        TestManager um = new TestManager(users2, _groups);
        assertThrows(UserFileException.class, () -> um.createUser("bob"));
        assertThrows(NoSuchUserException.class, () -> um.getUserByNameUnchecked("bob"));
    }
}
