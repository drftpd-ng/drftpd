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

import com.cedarsoftware.util.io.JsonWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.InputStream;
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
    @EnabledOnOs(OS.WINDOWS)
    public void testFileHeldOpenKeepsTheOldFileAndLeavesNoTempFile() throws Exception {
        File target = new File(_dir, "bob.json");
        Files.writeString(target.toPath(), "old");
        try (InputStream reader = Files.newInputStream(target.toPath())) {
            SafeFileOutputStream out = new SafeFileOutputStream(target);
            out.write("new".getBytes());
            assertThrows(java.io.IOException.class, out::close);
        }
        assertEquals("old", Files.readString(target.toPath()));
        assertEquals(List.of("bob.json"), List.of(_dir.list()));
    }

    @Test
    public void testFailureReachesTheCallerThroughJsonWriter() throws Exception {
        // JsonWriter.close() drops the exception of the stream it closes
        File target = new File(_dir, "bob.json");
        assertTrue(target.mkdir());
        assertTrue(new File(target, "keep").createNewFile());
        java.io.IOException e = assertThrows(java.io.IOException.class, () -> {
            try (SafeFileOutputStream out = new SafeFileOutputStream(target);
                 JsonWriter writer = new JsonWriter(out)) {
                writer.write(List.of("new"));
            }
        });
        assertTrue(e.getMessage().contains("bob.json"), e.getMessage());
        assertEquals(List.of("bob.json"), List.of(_dir.list()));
    }

    @Test
    public void testFailureIsReportedOnceMoreAtMost() throws Exception {
        File target = new File(_dir, "bob.json");
        assertTrue(target.mkdir());
        assertTrue(new File(target, "keep").createNewFile());
        SafeFileOutputStream out = new SafeFileOutputStream(target);
        out.write('x');
        java.io.IOException first = assertThrows(java.io.IOException.class, out::close);
        java.io.IOException second = assertThrows(java.io.IOException.class, out::close);
        assertNotSame(first, second, "try-with-resources can't add an exception to itself");
        out.close();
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
}
