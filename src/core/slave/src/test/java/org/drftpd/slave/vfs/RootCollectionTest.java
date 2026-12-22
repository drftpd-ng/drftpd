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
package org.drftpd.slave.vfs;

import org.drftpd.slave.Slave;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileNotFoundException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RootCollectionTest {

    @TempDir
    Path tmp;

    /**
     * Root keeps the canonical path of its directory. Where the temp directory is reached through a symlink
     * (/var -> /private/var on macOS), compare with the real path, or every path assertion fails there.
     */
    @BeforeEach
    void useRealTempPath() throws Exception {
        tmp = tmp.toRealPath();
    }

    /** A Slave without running its constructor (it needs a master connection); only the thread count is used. */
    private static Slave fakeSlave() throws Exception {
        Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) unsafeField.get(null);
        Slave slave = (Slave) unsafe.allocateInstance(Slave.class);
        Field threads = Slave.class.getDeclaredField("_rootCollectionThreads");
        threads.setAccessible(true);
        threads.setInt(slave, 1);
        return slave;
    }

    private RootCollection collection(String... rootNames) throws Exception {
        java.util.ArrayList<Root> roots = new java.util.ArrayList<>();
        for (String n : rootNames) {
            roots.add(new Root(Files.createDirectories(tmp.resolve(n)).toString()));
        }
        return new RootCollection(fakeSlave(), roots);
    }

    private void touch(String rel) throws Exception {
        Path p = tmp.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, "x");
    }

    private static List<String> paths(List<Root> roots) {
        return roots.stream().map(Root::getPath).toList();
    }

    @Test
    void fileInTwoRootsIsListedOncePerRoot() throws Exception {
        RootCollection rc = collection("a", "b");
        touch("a/dir/f.txt");
        touch("b/dir/f.txt");
        List<Root> found = rc.getMultipleRootsForFile("/dir/f.txt");
        assertEquals(2, found.size());
        assertEquals(List.of(tmp.resolve("a").toString(), tmp.resolve("b").toString()), paths(found));
        assertEquals(2, rc.getMultipleFiles("/dir/f.txt").size());
    }

    @Test
    void fileInOneRootIsListedOnce() throws Exception {
        RootCollection rc = collection("a", "b");
        touch("b/dir/f.txt");
        List<Root> found = rc.getMultipleRootsForFile("/dir/f.txt");
        assertEquals(List.of(tmp.resolve("b").toString()), paths(found));
        assertEquals(1, rc.getMultipleFiles("/dir/f.txt").size());
    }

    @Test
    void singleRootCollectionListsItOnce() throws Exception {
        RootCollection rc = collection("a");
        touch("a/f.txt");
        assertEquals(List.of(tmp.resolve("a").toString()), paths(rc.getMultipleRootsForFile("/f.txt")));
    }

    @Test
    void missingFileThrows() throws Exception {
        RootCollection rc = collection("a", "b");
        assertThrows(FileNotFoundException.class, () -> rc.getMultipleRootsForFile("/nope"));
        assertThrows(FileNotFoundException.class, () -> rc.getMultipleFiles("/nope"));
    }

    @Test
    void getRootForFileReturnsFirstRootHoldingTheFile() throws Exception {
        RootCollection rc = collection("a", "b");
        touch("a/f.txt");
        touch("b/f.txt");
        touch("b/only-b.txt");
        assertEquals(tmp.resolve("a").toString(), rc.getRootForFile("/f.txt").getPath());
        assertEquals(tmp.resolve("b").toString(), rc.getRootForFile("/only-b.txt").getPath());
        assertEquals(new File(tmp.resolve("a").toFile(), "f.txt").getAbsoluteFile(), rc.getFile("/f.txt").getAbsoluteFile());
        assertThrows(FileNotFoundException.class, () -> rc.getRootForFile("/nope"));
    }
}
