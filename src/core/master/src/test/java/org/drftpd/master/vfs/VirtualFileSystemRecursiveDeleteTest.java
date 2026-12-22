/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */
package org.drftpd.master.vfs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The removal of the on-disk VFS entries of a deleted inode.
 */
public class VirtualFileSystemRecursiveDeleteTest {

    @TempDir
    File _tmp;

    private File tree() throws IOException {
        File rel = new File(_tmp, "Rel-GRP");
        File sample = new File(rel, "Sample");
        assertTrue(sample.mkdirs());
        assertTrue(new File(rel, "Empty").mkdir());
        Files.writeString(new File(rel, VirtualFileSystem.dirName).toPath(), "{}");
        Files.writeString(new File(rel, "a.rar").toPath(), "{}");
        Files.writeString(new File(sample, VirtualFileSystem.dirName).toPath(), "{}");
        Files.writeString(new File(sample, "s.mkv").toPath(), "{}");
        return rel;
    }

    // Characterization: the results the old code gave for the inputs it handled

    @Test
    void nestedTreeIsRemoved() throws Exception {
        File rel = tree();
        assertTrue(VirtualFileSystem.recursiveDelete(rel));
        assertFalse(rel.exists());
        assertTrue(_tmp.exists(), "the parent must stay");
    }

    @Test
    void singleFileIsRemoved() throws Exception {
        File rel = tree();
        File file = new File(rel, "a.rar");
        assertTrue(VirtualFileSystem.recursiveDelete(file));
        assertFalse(file.exists());
        assertTrue(new File(rel, "Sample/s.mkv").exists(), "siblings must stay");
    }

    @Test
    void emptyDirectoryIsRemoved() throws Exception {
        File empty = new File(tree(), "Empty");
        assertTrue(VirtualFileSystem.recursiveDelete(empty));
        assertFalse(empty.exists());
    }

    @Test
    void missingEntryIsNoError() {
        assertTrue(VirtualFileSystem.recursiveDelete(new File(_tmp, "missing")));
    }

    // Failures: logged, reported, and no exception halfway

    /**
     * listFiles() returns null on an I/O error: this threw a NullPointerException out of the delete.
     */
    @Test
    void unlistableDirectoryDoesNotThrow() throws Exception {
        File rel = tree();
        File unlistable = new File(rel.getPath()) {
            @Override
            public File[] listFiles() {
                return null;
            }
        };
        assertFalse(VirtualFileSystem.recursiveDelete(unlistable));
        assertTrue(rel.exists(), "a directory with content cannot be removed");
    }

    /**
     * The listing failed but the directory was empty and is gone: nothing is left, so no failure is reported.
     */
    @Test
    void unlistableEmptyDirectoryThatIsRemovedIsNotReported() throws Exception {
        File empty = new File(tree(), "Empty");
        File unlistable = new File(empty.getPath()) {
            @Override
            public File[] listFiles() {
                return null;
            }
        };
        assertTrue(VirtualFileSystem.recursiveDelete(unlistable));
        assertFalse(empty.exists());
    }

    @Test
    void failedDeleteIsRetriedOnceAndReported() throws Exception {
        File real = new File(tree(), "a.rar");
        AtomicInteger calls = new AtomicInteger();
        File locked = new File(real.getPath()) {
            @Override
            public boolean delete() {
                calls.incrementAndGet();
                return false;
            }
        };
        assertFalse(VirtualFileSystem.recursiveDelete(locked));
        assertEquals(2, calls.get());
        assertTrue(real.exists());
    }

    @Test
    void deleteThatSucceedsOnTheRetryIsNotReported() throws Exception {
        File real = new File(tree(), "a.rar");
        AtomicInteger calls = new AtomicInteger();
        File busy = new File(real.getPath()) {
            @Override
            public boolean delete() {
                return calls.incrementAndGet() > 1 && super.delete();
            }
        };
        assertTrue(VirtualFileSystem.recursiveDelete(busy));
        assertFalse(real.exists());
    }
}
