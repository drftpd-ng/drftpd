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
        for (String rel : new String[]{"/..", "/../x", "/a/../../x", "/a//b", "/", "", "/./x"}) {
            assertThrows(IllegalArgumentException.class, () -> SrrStore.target(srr, "MOVIES", rel), rel);
        }
        assertThrows(IllegalArgumentException.class, () -> SrrStore.target(srr, "..", "/x"));
        // separators and drive letters inside a name are encoded, so they stay inside the section directory
        assertEquals(srr.resolve("MOVIES").resolve("a%5C..%5Cb.srr"), SrrStore.target(srr, "MOVIES", "/a\\..\\b"));
        assertEquals(srr.resolve("MOVIES").resolve("c%3Ax.srr"), SrrStore.target(srr, "MOVIES", "/c:x"));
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
    @Test
    public void sceneNamesThatLookLikeWindowsDevicesAreMappedNotRefused() {
        Path srr = tmp.resolve("srr");
        assertEquals(srr.resolve("MOVIES").resolve("%43on.Air.1997.1080p.BluRay.x264-GRP.srr"),
                SrrStore.target(srr, "MOVIES", "/Con.Air.1997.1080p.BluRay.x264-GRP"));
        assertEquals(srr.resolve("MP3").resolve("%61ux.srr"), SrrStore.target(srr, "MP3", "/aux"));
        assertEquals(srr.resolve("%4EUL").resolve("Rel.srr"), SrrStore.target(srr, "NUL", "/Rel"));
        assertEquals(srr.resolve("TV").resolve("%50rn.Show").resolve("%4CPT1.srr"),
                SrrStore.target(srr, "TV", "/Prn.Show/LPT1"));
        // names that only start like a device name are left alone
        assertEquals(srr.resolve("MOVIES").resolve("Console.Wars-GRP.srr"),
                SrrStore.target(srr, "MOVIES", "/Console.Wars-GRP"));
        assertEquals(srr.resolve("MOVIES").resolve("COM10.srr"), SrrStore.target(srr, "MOVIES", "/COM10"));
    }

    @Test
    public void trailingDotsAndSpacesAreMapped() {
        assertEquals("name%2E", SrrStore.encodeSegment("name."));
        assertEquals("name.%2E", SrrStore.encodeSegment("name.."));
        assertEquals("name%20", SrrStore.encodeSegment("name "));
        assertEquals("..%2E", SrrStore.encodeSegment("..."));
        assertEquals(tmp.resolve("MOVIES").resolve("Show%2E").resolve("CD1.srr"),
                SrrStore.target(tmp, "MOVIES", "/Show./CD1"));
    }

    @Test
    public void mappingIsReversible() {
        for (String name : new String[]{"Con.Air.1997.1080p.BluRay.x264-GRP", "aux", "name.", "name ", "100%_Rel",
                "a%2Eb", "x<y>z|?*\"", "tab\tname", "LPT\u00b9.x", "Rel-GRP", "..."}) {
            String encoded = SrrStore.encodeSegment(name);
            assertEquals(name, SrrStore.decodeSegment(encoded), encoded);
            assertFalse(encoded.endsWith(".") || encoded.endsWith(" "), encoded);
            assertFalse(encoded.matches("(?i)(CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9])(\\..*)?"), encoded);
            assertFalse(encoded.matches(".*[<>:\"/\\\\|?*\\x00-\\x1f].*"), encoded);
        }
    }

    @Test
    public void twoReleasesNeverShareAFile() {
        // each pair would collide with a naive mapping (dropping or appending a character)
        String[][] pairs = {{"name.", "name%2E"}, {"name.", "name"}, {"Con.Air", "%43on.Air"}, {"Con.Air", "Con.Air_"},
                {"aux", "aux_"}, {"a%b", "a%25b"}, {"a:b", "a%3Ab"}, {"name ", "name%20"}};
        Path srr = tmp.resolve("srr");
        for (String[] pair : pairs) {
            assertNotEquals(SrrStore.target(srr, "S", "/" + pair[0]), SrrStore.target(srr, "S", "/" + pair[1]),
                    pair[0] + " / " + pair[1]);
        }
    }

    @Test
    public void fileInPlaceOfADirectoryGivesAClearError() throws IOException {
        Path srr = tmp.resolve("srr");
        Files.createDirectories(srr);
        Files.write(srr.resolve("MOVIES"), new byte[]{1});
        IOException e = assertThrows(IOException.class,
                () -> SrrStore.write(SrrStore.target(srr, "MOVIES", "/Rel-GRP"), new byte[]{2}));
        assertTrue(e.getMessage().contains("is not a directory"), e.getMessage());

        Path target = SrrStore.target(srr, "TV", "/Rel-GRP");
        Files.createDirectories(target);
        e = assertThrows(IOException.class, () -> SrrStore.write(target, new byte[]{2}));
        assertTrue(e.getMessage().contains("is a directory"), e.getMessage());
    }
}
