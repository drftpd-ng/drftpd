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
package org.drftpd.master.io;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class SafeFileOutputStreamTest {

    @TempDir
    File _dir;

    @Test
    public void testWriteReplacesTarget() throws Exception {
        File target = new File(_dir, "bob.json");
        Files.writeString(target.toPath(), "old");
        try (SafeFileOutputStream out = new SafeFileOutputStream(target)) {
            out.write("new".getBytes());
        }
        assertEquals("new", Files.readString(target.toPath()));
        assertEquals(List.of("bob.json"), List.of(_dir.list()));
    }

    @Test
    public void testNothingWrittenLeavesNoTempFile() throws Exception {
        File target = new File(_dir, "bob.json");
        Files.writeString(target.toPath(), "old");
        new SafeFileOutputStream(target).close();
        assertEquals("old", Files.readString(target.toPath()));
        assertEquals(List.of("bob.json"), List.of(_dir.list()));
    }

    @Test
    public void testFailedRenameLeavesNoTempFile() throws Exception {
        // the target is a non-empty directory: it can't be deleted, so the temp file can't take its place
        File target = new File(_dir, "bob.json");
        assertTrue(target.mkdir());
        assertTrue(new File(target, "keep").createNewFile());
        SafeFileOutputStream out = new SafeFileOutputStream(target);
        out.write('x');
        assertThrows(java.io.IOException.class, out::close);
        assertEquals(List.of("bob.json"), List.of(_dir.list()));
    }

    @Test
    public void testTargetDoesNotExistYet() throws Exception {
        File target = new File(_dir, "new.json");
        try (SafeFileOutputStream out = new SafeFileOutputStream(target)) {
            out.write("fresh".getBytes());
        }
        assertEquals("fresh", Files.readString(target.toPath()));
        assertEquals(List.of("new.json"), List.of(_dir.list()));
    }

    @Test
    public void testFailedMoveKeepsOldFile() throws Exception {
        File target = new File(_dir, "bob.json");
        Files.writeString(target.toPath(), "old");
        File missingTemp = new File(_dir, "does-not-exist.tmp");
        assertThrows(java.io.IOException.class, () -> AtomicFiles.replace(missingTemp.toPath(), target.toPath()));
        assertEquals("old", Files.readString(target.toPath()));
    }

    @Test
    public void testReplaceOverwritesWithoutDeleting() throws Exception {
        File target = new File(_dir, "bob.json");
        File temp = new File(_dir, "bob.tmp");
        Files.writeString(target.toPath(), "old");
        Files.writeString(temp.toPath(), "new");
        AtomicFiles.replace(temp.toPath(), target.toPath());
        assertEquals("new", Files.readString(target.toPath()));
        assertFalse(temp.exists());
    }

    @Test
    public void testFailedStreamKeepsOldFileAndLeavesNoTemp() throws Exception {
        File target = new File(_dir, "bob.json");
        Files.writeString(target.toPath(), "old");
        SafeFileOutputStream out = new SafeFileOutputStream(target);
        out.close();
        assertEquals("old", Files.readString(target.toPath()));
        assertEquals(List.of("bob.json"), List.of(_dir.list()));
    }

    @Test
    public void testMaximumLengthTargetNameCanBeWritten() throws Exception {
        // 255 is the file name limit of Windows and Linux: the temp file must not need a longer name
        File target = new File(_dir, "a".repeat(255));
        for (int i = 0; i < 2; i++) {
            // the second round replaces the first
            try (SafeFileOutputStream out = new SafeFileOutputStream(target)) {
                out.write(("v" + i).getBytes());
            }
            assertEquals("v" + i, Files.readString(target.toPath()));
        }
        assertEquals(List.of(target.getName()), List.of(_dir.list()));
    }

    @Test
    public void testTempFileNameIsIndependentOfTargetName() throws Exception {
        File target = new File(_dir, "a".repeat(255));
        try (SafeFileOutputStream out = new SafeFileOutputStream(target)) {
            out.write('x');
            for (String name : _dir.list()) {
                if (!name.equals(target.getName())) {
                    assertTrue(name.length() < 32, name);
                }
            }
        }
    }

    @Test
    public void testFailedFlushThrowsTheIOExceptionNotAnNPE() throws Exception {
        // A flush or fsync that fails (for example SyncFailedException on some network mounts) must reach
        // the caller as that IOException; closing the stream a second time used to turn it into an NPE.
        File target = new File(_dir, "bob.json");
        Files.writeString(target.toPath(), "old");
        SafeFileOutputStream out = new SafeFileOutputStream(target);
        out.write("new".getBytes());

        Field field = SafeFileOutputStream.class.getDeclaredField("_out");
        field.setAccessible(true);
        FileOutputStream real = (FileOutputStream) field.get(out);
        File other = new File(_dir, "failing.tmp");
        FileOutputStream failing = new FileOutputStream(other) {
            @Override
            public void flush() throws IOException {
                throw new IOException("simulated flush failure");
            }
        };
        real.close();
        field.set(out, failing);

        IOException e = assertThrows(IOException.class, out::close);
        assertEquals("simulated flush failure", e.getMessage());
        assertEquals("old", Files.readString(target.toPath()));
        assertTrue(other.delete());
        assertEquals(List.of("bob.json"), List.of(_dir.list()));
    }
}
