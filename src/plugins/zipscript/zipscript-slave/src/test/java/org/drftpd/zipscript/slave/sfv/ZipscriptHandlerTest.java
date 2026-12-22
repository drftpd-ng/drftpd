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
package org.drftpd.zipscript.slave.sfv;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class ZipscriptHandlerTest {

    @TempDir
    Path dir;

    @Test
    void strictCheck() throws IOException {
        Path good = Files.writeString(dir.resolve("good.sfv"), "a.rar 00000001\r\n");
        assertDoesNotThrow(() -> ZipscriptHandler.checkStrict(good.toFile()));

        Path bad = Files.writeString(dir.resolve("bad.sfv"), "a.rar\r\n");
        IOException e = assertThrows(IOException.class, () -> ZipscriptHandler.checkStrict(bad.toFile()));
        assertEquals("Invalid SFV: line 1 is not a file name and a CRC", e.getMessage());
    }
}
