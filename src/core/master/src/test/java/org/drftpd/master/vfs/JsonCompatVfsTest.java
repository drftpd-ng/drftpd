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

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.drftpd.master.tests.JsonCompat.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * VFS inodes (.dirProperties, files, links) as written by DrFTPD 4.x (json-compat fixtures), read through
 * {@link VirtualFileSystem}. A file the VFS cannot parse is deleted and the directory recreated with default
 * owners, so the owner checks below also prove the file was not thrown away.
 */
public class JsonCompatVfsTest {

    private static final String BASE = "jsoncompat-vfs";
    private static VirtualFileSystem vfs;

    @BeforeAll
    static void setUp() throws Exception {
        vfs = VirtualFileSystem.getVirtualFileSystem();
        copyTree(fixture("vfs"), Path.of(VirtualFileSystem.fileSystemPath, BASE));
        vfs.getRoot().setFiles(new String[]{BASE});
        // The directories above the fixtures have no .dirProperties: the VFS creates them empty, tell them their content
        for (String dir : new String[]{"", "/generated", "/bed"}) {
            VirtualFileSystemDirectory d = (VirtualFileSystemDirectory) vfs.getInodeByPath("/" + BASE + dir);
            d.setFiles(new File(VirtualFileSystem.fileSystemPath + d.getPath()).list((f, n) -> !n.equals(VirtualFileSystem.dirName)));
        }
    }

    @AfterAll
    static void tearDown() throws Exception {
        vfs.getRoot().getInodeByName(BASE).delete();
        deleteTree(new File(VirtualFileSystem.fileSystemPath, BASE));
    }

    private static VirtualFileSystemInode read(String path) throws Exception {
        VirtualFileSystemInode inode = vfs.getInodeByPath("/" + BASE + path);
        assertFinalTransientFieldsSet(inode);
        File json = new File(VirtualFileSystem.fileSystemPath + "/" + BASE + path
                + (inode.isDirectory() ? "/" + VirtualFileSystem.dirName : ""));
        assertTrue(json.isFile(), json + " was deleted while reading it");
        return inode;
    }

    /** Writes the inode with the production writer and reads it again from disk */
    private static void roundTrip(VirtualFileSystemInode inode) throws Exception {
        vfs.writeInode(inode);
        VirtualFileSystemInode again = vfs.loadInode(inode.getPath());
        assertFinalTransientFieldsSet(again);
        assertSameState(inode, again);
    }

    /** The slave reference counts, whatever the class of the counters (AtomicInteger or Integer, see #494) */
    private static int refCount(VirtualFileSystemDirectory dir, String slave) {
        Map<?, ?> counts = (Map<?, ?>) field(dir, "_slaveRefCounts");
        Object count = counts.get(slave);
        assertNotNull(count, "no count for " + slave + " in " + counts);
        return ((Number) count).intValue();
    }

    private static Set<?> refCountSlaves(VirtualFileSystemDirectory dir) {
        return ((Map<?, ?>) field(dir, "_slaveRefCounts")).keySet();
    }

    @Test
    public void generatedDirectoryWithChildren() throws Exception {
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) read("/generated/Compat.Release-GRP");
        assertEquals("compatuser", dir.getUsername());
        assertEquals("compatgroup", dir.getGroup());
        assertEquals(1700000000000L, dir.getCreationTime());
        assertEquals(1700000012000L, dir.getLastModified());
        assertFalse((Boolean) field(dir, "_placeHolderLastModified"));
        assertEquals(15000321L, dir.getSize());
        assertEquals(Set.of("slave1", "slave2"), refCountSlaves(dir));
        assertEquals(2, refCount(dir, "slave1"));
        assertEquals(2, refCount(dir, "slave2"));
        assertEquals(2, dir.getRefCountForSlave("slave1"));
        assertEquals(Set.of("(link)-Compat.Release-GRP", "Sample", "compat.r00", "compat.sfv"), dir.getInodeNames());
        roundTrip(dir);

        VirtualFileSystemFile file = (VirtualFileSystemFile) read("/generated/Compat.Release-GRP/compat.r00");
        assertEquals("compatuser", file.getUsername());
        assertEquals("compatgroup", file.getGroup());
        assertEquals(15000000L, file.getSize());
        assertEquals(Set.of("slave1", "slave2"), file.getSlaves());
        assertTyped(3238282693L, file.getKeyedMap().get(VirtualFileSystemFile.CRC));
        assertTyped(1234L, file.getKeyedMap().get(VirtualFileSystemFile.XFERTIME));
        assertEquals(3238282693L, file.getChecksum());
        assertEquals(1234L, file.getXfertime());
        assertEquals(1700000010000L, file.getCreationTime());
        assertEquals(1700000011000L, file.getLastModified());
        roundTrip(file);

        VirtualFileSystemFile sfv = (VirtualFileSystemFile) read("/generated/Compat.Release-GRP/compat.sfv");
        assertEquals(321L, sfv.getSize());
        assertEquals(Set.of("slave2"), sfv.getSlaves());
        assertEquals(0x1234ABCDL, sfv.getChecksum());
        roundTrip(sfv);

        VirtualFileSystemLink link = (VirtualFileSystemLink) read("/generated/Compat.Release-GRP/(link)-Compat.Release-GRP");
        assertEquals("/Compat.Release-GRP/Sample", link.getLinkPath());
        assertEquals("drftpd", link.getUsername());
        roundTrip(link);

        VirtualFileSystemDirectory sample = (VirtualFileSystemDirectory) read("/generated/Compat.Release-GRP/Sample");
        assertEquals("compatuser", sample.getUsername());
        assertEquals(1, refCount(sample, "slave1"));
        VirtualFileSystemFile mkv = (VirtualFileSystemFile) read("/generated/Compat.Release-GRP/Sample/sample.mkv");
        assertEquals("other", mkv.getUsername());
        assertEquals("othergroup", mkv.getGroup());
        assertEquals(Set.of("slave1"), mkv.getSlaves());
        roundTrip(sample);
        roundTrip(mkv);
    }

    /** Counts stored as AtomicInteger objects, as DrFTPD 4.x writes them */
    @Test
    public void atomicIntegerRefCounts() throws Exception {
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) read("/bed/APPS");
        assertEquals(108, refCount(dir, "slave1"));
        assertEquals(104, refCount(dir, "slave2"));
    }

    /**
     * Counts stored as Integer objects, as written once #494 is merged. The AtomicInteger code of this branch cannot
     * use them: inodeLoadCompleted() fails with a ClassCastException and the VFS deletes the file. Enable with #494.
     */
    @Disabled("Needs #494 (Integer slave reference counts)")
    @Test
    public void integerRefCounts() throws Exception {
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) read("/generated/Compat.IntegerRefCounts-GRP");
        assertEquals("compatuser", dir.getUsername());
        assertEquals("compatgroup", dir.getGroup());
        assertEquals(18000L, dir.getSize());
        assertEquals(1700000020000L, dir.getCreationTime());
        assertEquals(Set.of("slave1", "slave2"), refCountSlaves(dir));
        assertEquals(17, refCount(dir, "slave1"));
        assertEquals(1, refCount(dir, "slave2"));
        roundTrip(dir);
    }

    @Test
    public void generatedRoot() throws Exception {
        VirtualFileSystemInode root = read("/generated/Compat.Root");
        assertInstanceOf(VirtualFileSystemRoot.class, root);
        assertEquals("drftpd", root.getUsername());
        assertEquals(15000321L, root.getSize());
        assertEquals(2, refCount((VirtualFileSystemDirectory) root, "slave1"));
        // Not written back: a root is always written to userdata/vfs/.dirProperties, the round trip of the
        // directories covers the same fields
    }

    /**
     * A release of the test bed with zipscript data (SFVInfo), a class that is not on this classpath: the directory
     * must still load with its owner and counts, not be deleted (a site that removed a plugin keeps its VFS).
     */
    @Test
    public void bedDirectoryWithDataOfMissingPlugin() throws Exception {
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) read("/bed/APPS/SFV-Release");
        assertEquals("rfq20437", dir.getUsername());
        assertEquals("request", dir.getGroup());
        assertEquals(122934L, dir.getSize());
        assertEquals(2, refCount(dir, "slave1"));
        assertEquals(2, refCount(dir, "slave2"));
        assertEquals(3, dir.getPluginMap().size());
    }

    /** Real files of the test bed: a directory, a file with a checksum above Integer.MAX_VALUE, a link, the root */
    @Test
    public void bedInodes() throws Exception {
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) read("/bed/APPS");
        assertEquals("drftpd", dir.getUsername());
        assertEquals("drftpd", dir.getGroup());
        assertEquals(427308L, dir.getSize());
        assertEquals(1796860044502L, dir.getCreationTime());
        assertEquals(1796902291882L, dir.getLastModified());
        assertTrue(dir.getKeyedMap().isEmpty());
        assertTrue(dir.getPluginMap().isEmpty());
        roundTrip(dir);

        VirtualFileSystemFile file = (VirtualFileSystemFile) read("/bed/APPS/r01.rar");
        assertEquals("rfa0437", file.getUsername());
        assertEquals("request", file.getGroup());
        assertEquals(40960L, file.getSize());
        assertEquals(Set.of("slave1"), file.getSlaves());
        assertEquals(3238282693L, file.getChecksum());
        assertTyped(1L, file.getKeyedMap().get(VirtualFileSystemFile.XFERTIME));
        roundTrip(file);

        VirtualFileSystemLink link = (VirtualFileSystemLink) read("/bed/APPS/(no-sample)-REQUESTS-FILLED-for.alice-tbreq2220");
        assertEquals("/REQUESTS/FILLED-for.alice-tbreq2220/", link.getLinkPath());
        assertEquals(1796581381831L, link.getCreationTime());
        roundTrip(link);

        VirtualFileSystemInode root = read("/bed/Root");
        assertInstanceOf(VirtualFileSystemRoot.class, root);
        assertEquals(122674444L, root.getSize());
        assertEquals(630, refCount((VirtualFileSystemDirectory) root, "slave1"));
        assertEquals(540, refCount((VirtualFileSystemDirectory) root, "slave2"));
    }
}
