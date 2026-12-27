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
import java.nio.file.Files;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A save that fails halfway, for example because a list changes while it is written, keeps the previous file.
 */
class JsonDataTest {

    @TempDir
    File _dir;

    /** Like an ArrayList that is changed by another thread after the first elements are written */
    private static class ChangingList extends AbstractList<String> {
        @Override
        public String get(int index) {
            if (index > 1000) {
                throw new ConcurrentModificationException();
            }
            return "a value that is long enough to fill the buffers " + index;
        }

        @Override
        public int size() {
            return 2000;
        }
    }

    @Test
    void aFailedSaveKeepsThePreviousFile() throws Exception {
        File target = new File(_dir, "bob.json");
        Files.writeString(target.toPath(), "old");
        assertThrows(RuntimeException.class, () -> {
            try (SafeFileOutputStream out = new SafeFileOutputStream(target)) {
                JsonData.write(out, new ArrayList<Object>(List.of("first", new ChangingList())));
            }
        });
        assertEquals("old", Files.readString(target.toPath()));
        assertEquals(List.of("bob.json"), List.of(_dir.list()));
    }

    @Test
    void aSaveReplacesTheFile() throws Exception {
        File target = new File(_dir, "bob.json");
        Files.writeString(target.toPath(), "old");
        try (SafeFileOutputStream out = new SafeFileOutputStream(target)) {
            JsonData.write(out, new ArrayList<>(List.of("new")));
        }
        assertTrue(Files.readString(target.toPath()).contains("\"new\""));
    }
}
