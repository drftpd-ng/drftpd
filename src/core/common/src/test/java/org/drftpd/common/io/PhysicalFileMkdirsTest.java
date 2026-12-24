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
package org.drftpd.common.io;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class PhysicalFileMkdirsTest {

    @TempDir
    Path dir;

    @Test
    public void createsTheMissingDirectories() throws IOException {
        PhysicalFile target = new PhysicalFile(dir.toFile(), "a" + File.separator + "b");
        target.mkdirs2();
        assertTrue(target.isDirectory());
        target.mkdirs2();
    }

    /** Two uploads into the same new directory: the other one creates it between exists() and mkdirs(). */
    @Test
    public void aDirectoryCreatedByAnotherThreadInTheMeantimeIsNoError() throws IOException {
        PhysicalFile target = new PhysicalFile(dir.toFile(), "a") {
            @Override
            public boolean mkdirs() {
                super.mkdirs();
                return false; // what the thread gets which lost the race
            }
        };
        target.mkdirs2();
        assertTrue(target.isDirectory());
    }

    @Test
    public void aFileInTheWayStillFails() throws IOException {
        Files.createFile(dir.resolve("a"));
        PhysicalFile target = new PhysicalFile(dir.toFile(), "a" + File.separator + "b");
        assertThrows(PermissionDeniedException.class, target::mkdirs2);
    }
}
