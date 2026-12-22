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
package org.drftpd.master.vfs;

import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.UserFileException;
import org.drftpd.master.usermanager.encryptedjavabeans.EncryptedBeanUserManager;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Reads the json-compat fixtures of a plugin (files written by DrFTPD 4.x) through the production code: the VFS for
 * json-compat/vfs, the user manager for json-compat/users. The tests must keep passing, unchanged, when the json
 * library is upgraded. Same checks as org.drftpd.master.tests.JsonCompat of drftpd-master, whose test classes the
 * plugins cannot use.
 */
public final class PluginJsonCompat {

    private static final String BASE = "jsoncompat-plugin";

    private PluginJsonCompat() {
    }

    public static Path fixture(String path) throws Exception {
        URL url = PluginJsonCompat.class.getResource("/json-compat/" + path);
        assertNotNull(url, "Missing fixture json-compat/" + path);
        return Path.of(url.toURI());
    }

    private static void copyTree(Path source, Path target) throws IOException {
        try (Stream<Path> s = Files.walk(source)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path dest = target.resolve(source.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(dest);
                } else {
                    Files.copy(p, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (Files.exists(dir)) {
            try (Stream<Path> s = Files.walk(dir)) {
                for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    /** Copies json-compat/vfs under userdata/vfs/jsoncompat-plugin and makes the VFS see it */
    public static void setUpVfs() throws Exception {
        VirtualFileSystem vfs = VirtualFileSystem.getVirtualFileSystem();
        Path base = Path.of(VirtualFileSystem.fileSystemPath, BASE);
        copyTree(fixture("vfs"), base);
        vfs.getRoot().setFiles(new String[]{BASE});
        // The directories above the fixtures have no .dirProperties: the VFS creates them empty, tell them their content
        try (Stream<Path> s = Files.walk(base)) {
            for (Path p : s.filter(Files::isDirectory).filter(p -> !Files.exists(p.resolve(VirtualFileSystem.dirName))).toList()) {
                VirtualFileSystemDirectory d = (VirtualFileSystemDirectory) vfs.getInodeByPath(
                        "/" + BASE + ("/" + base.relativize(p).toString().replace('\\', '/')).replaceAll("/$", ""));
                d.setFiles(p.toFile().list((f, n) -> !n.equals(VirtualFileSystem.dirName)));
            }
        }
    }

    public static void tearDownVfs() throws Exception {
        VirtualFileSystem.getVirtualFileSystem().getRoot().getInodeByName(BASE).delete();
        deleteTree(Path.of(VirtualFileSystem.fileSystemPath, BASE));
    }

    /** Reads the inode json-compat/vfs/{@code path} and checks the VFS did not delete it as unreadable */
    public static VirtualFileSystemInode read(String path) throws Exception {
        VirtualFileSystemInode inode = VirtualFileSystem.getVirtualFileSystem().getInodeByPath("/" + BASE + path);
        File json = new File(VirtualFileSystem.fileSystemPath + "/" + BASE + path
                + (inode.isDirectory() ? "/" + VirtualFileSystem.dirName : ""));
        assertTrue(json.isFile(), json + " was deleted while reading it");
        return inode;
    }

    /** Writes the inode with the production writer, reads it again and compares */
    public static void roundTrip(VirtualFileSystemInode inode) throws Exception {
        VirtualFileSystem vfs = VirtualFileSystem.getVirtualFileSystem();
        vfs.writeInode(inode);
        assertSameState(inode, vfs.loadInode(inode.getPath()));
    }

    /** The user manager of a default install, it works on userdata/users/javabeans */
    public static class UserManager extends EncryptedBeanUserManager {
        private final List<Path> _copied = new ArrayList<>();

        @Override
        protected void readPasscrypt() {
            _passcrypt = PASSCRYPT_BCRYPT;
        }

        public void copyFixture(String path, String name) throws Exception {
            Path file = getUserFile(name).toPath();
            Files.createDirectories(file.getParent());
            Files.copy(fixture(path), file, StandardCopyOption.REPLACE_EXISTING);
            _copied.add(file);
        }

        @Override
        public User loadUser(String name) throws UserFileException {
            return super.loadUser(name);
        }

        public void cleanUp() throws IOException {
            for (Path p : _copied) {
                Files.deleteIfExists(p);
            }
        }
    }

    public static void assertTyped(Object expected, Object actual) {
        assertNotNull(actual, "expected " + expected);
        assertEquals(expected.getClass(), actual.getClass(), "type of " + actual);
        assertEquals(expected, actual);
    }

    /** Compares all non static, non transient fields; values must have the same classes */
    public static void assertSameState(Object expected, Object actual) {
        List<String> diffs = new ArrayList<>();
        compare("", expected, actual, diffs, new IdentityHashMap<>());
        assertTrue(diffs.isEmpty(), "Differences after the round trip:\n" + String.join("\n", diffs));
    }

    private static void compare(String path, Object a, Object b, List<String> diffs, IdentityHashMap<Object, Object> seen) {
        if (a == null || b == null) {
            if (a != b) {
                diffs.add(path + ": " + a + " != " + b);
            }
            return;
        }
        if (a.getClass() != b.getClass()) {
            diffs.add(path + ": class " + a.getClass().getName() + " != " + b.getClass().getName());
            return;
        }
        if (seen.put(a, b) == b) {
            return;
        }
        if (a instanceof AtomicInteger ai) {
            if (ai.get() != ((AtomicInteger) b).get()) {
                diffs.add(path + ": " + a + " != " + b);
            }
        } else if (a.getClass().isArray()) {
            if (Array.getLength(a) != Array.getLength(b)) {
                diffs.add(path + ": length " + Array.getLength(a) + " != " + Array.getLength(b));
                return;
            }
            for (int i = 0; i < Array.getLength(a); i++) {
                compare(path + "[" + i + "]", Array.get(a, i), Array.get(b, i), diffs, seen);
            }
        } else if (a instanceof Map<?, ?> ma) {
            Map<?, ?> mb = (Map<?, ?>) b;
            if (!ma.keySet().equals(mb.keySet())) {
                diffs.add(path + ": keys " + ma.keySet() + " != " + mb.keySet());
                return;
            }
            for (Map.Entry<?, ?> e : ma.entrySet()) {
                compare(path + "{" + e.getKey() + "}", e.getValue(), mb.get(e.getKey()), diffs, seen);
            }
        } else if (a instanceof Set<?>) {
            if (!a.equals(b)) {
                diffs.add(path + ": " + a + " != " + b);
            }
        } else if (a instanceof Collection<?> ca) {
            Collection<?> cb = (Collection<?>) b;
            if (ca.size() != cb.size()) {
                diffs.add(path + ": size " + ca.size() + " != " + cb.size());
                return;
            }
            Iterator<?> ib = cb.iterator();
            int i = 0;
            for (Object ea : ca) {
                compare(path + "[" + i++ + "]", ea, ib.next(), diffs, seen);
            }
        } else if (a.getClass().getName().startsWith("org.drftpd.")) {
            for (Class<?> c = a.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers()) || Modifier.isTransient(f.getModifiers())) {
                        continue;
                    }
                    f.setAccessible(true);
                    try {
                        compare(path + "." + f.getName(), f.get(a), f.get(b), diffs, seen);
                    } catch (IllegalAccessException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
        } else if (!a.equals(b)) {
            diffs.add(path + ": " + a + " != " + b);
        }
    }
}
