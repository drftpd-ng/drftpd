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
package org.drftpd.srr.master;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

public class SrrStoreTest {

    @TempDir
    Path tmp;

    @Test
    public void targetMirrorsSectionAndReleasePath() {
        Path srr = tmp.resolve("srr");
        assertEquals(srr.resolve("MOVIES").resolve("Rel-GRP.srr"), SrrStore.target(srr, "MOVIES", "/Rel-GRP"));
        assertEquals(srr.resolve("TV").resolve("Show").resolve("CD1.srr"), SrrStore.target(srr, "TV", "/Show/CD1"));
        assertEquals(srr.resolve("default").resolve("Rel.srr"), SrrStore.target(srr, "", "Rel"));
    }

    @Test
    public void traversalIsRefused() {
        Path srr = tmp.resolve("srr");
        for (String rel : new String[]{"/..", "/../x", "/a/../../x", "/a//b", "/", "", "/a\\..\\b", "/c:x"}) {
            assertThrows(IllegalArgumentException.class, () -> SrrStore.target(srr, "MOVIES", rel), rel);
        }
        assertThrows(IllegalArgumentException.class, () -> SrrStore.target(srr, "..", "/x"));
    }

    @Test
    public void writeReplacesAndLeavesNoTemporaryFile() throws IOException {
        Path target = SrrStore.target(tmp.resolve("srr"), "MOVIES", "/Rel-GRP");
        SrrStore.write(target, new byte[]{1, 2});
        SrrStore.write(target, new byte[]{3});
        assertArrayEquals(new byte[]{3}, Files.readAllBytes(target));
        try (var files = Files.list(target.getParent())) {
            assertEquals(1, files.count());
        }
    }
}
