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
package org.drftpd.links.master.types.sorted;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class SortedValuesTest {

    private static final String U = SortedValues.DEFAULT_UNKNOWN;

    @Test
    void plainValuesAreKept() {
        assertEquals("Techno", SortedValues.clean("Techno", U));
        assertEquals("Drum & Bass", SortedValues.clean("Drum & Bass", U));
        assertEquals("Hip-Hop", SortedValues.clean("  Hip-Hop  ", U));
    }

    @Test
    void separatorsAreReplaced() {
        assertEquals("AC-DC", SortedValues.clean("AC/DC", U));
        assertEquals("a-b", SortedValues.clean("a\\b", U));
        assertEquals("What- Why", SortedValues.clean("What? Why*", U));
        assertEquals("etc-passwd", SortedValues.clean("../../etc/passwd", U));
        assertEquals(U, SortedValues.clean("/", U));
        assertEquals("a-b-c", SortedValues.clean("a:b|c", U));
        assertFalse(SortedValues.clean("../../etc/passwd", U).contains("/"));
    }

    @Test
    void dotDotAndHiddenNamesAreImpossible() {
        assertEquals(U, SortedValues.clean("..", U));
        assertEquals(U, SortedValues.clean(".", U));
        assertEquals(U, SortedValues.clean(" . . ", U));
        assertEquals("hidden", SortedValues.clean(".hidden", U));
        assertEquals("trailing", SortedValues.clean("trailing...", U));
        String traversal = SortedValues.clean("../../etc", U);
        assertFalse(traversal.contains(".."), traversal);
        assertFalse(traversal.startsWith("."), traversal);
        assertFalse(SortedValues.clean("a..b", U).contains(".."));
    }

    @Test
    void controlAndFormatCharactersAreDropped() {
        assertEquals("Rock Pop", SortedValues.clean("Rock\t\n\u0000Pop", U));
        assertEquals("Rock", SortedValues.clean("Ro​ck", U));
        assertEquals("evil", SortedValues.clean("‮evil", U));
        assertEquals("a b", SortedValues.clean("a 　b", U));
    }

    @Test
    void unicodeIsKeptAndNormalised() {
        assertEquals("Música Popular", SortedValues.clean("Música Popular", U));
        assertEquals("Ελληνικά", SortedValues.clean("Ελληνικά", U));
        assertEquals("日本語", SortedValues.clean("日本語", U));
        // decomposed e + combining acute becomes the composed form
        assertEquals("é", SortedValues.clean("é", U));
    }

    @Test
    void emptyOrMissingGoesToUnknown() {
        assertEquals(U, SortedValues.clean(null, U));
        assertEquals(U, SortedValues.clean("", U));
        assertEquals(U, SortedValues.clean("   ", U));
        assertEquals(U, SortedValues.clean("​", U));
        assertEquals("Other", SortedValues.clean("", "Other"));
    }

    @Test
    void longValuesAreCutByUtf8Bytes() {
        int max = SortedValues.MAX_BYTES;
        assertEquals(max, SortedValues.clean("x".repeat(500), U).length());
        // 2-byte characters: 100 of them, never half of one
        String e = SortedValues.clean("\u00e9".repeat(300), U);
        assertEquals(max / 2, e.length());
        // 3-byte characters: 66 fit in 200 bytes
        String cjk = SortedValues.clean("\u65e5".repeat(300), U);
        assertEquals(66, cjk.length());
        assertTrue(cjk.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= max);
        // 4-byte code points (surrogate pairs) are not split
        String emoji = SortedValues.clean("\uD83C\uDFB5".repeat(100), U);
        assertEquals(50, emoji.codePointCount(0, emoji.length()));
        assertFalse(Character.isHighSurrogate(emoji.charAt(emoji.length() - 1)));
        // mixed: 199 ASCII + a 2-byte char does not fit
        assertEquals("a".repeat(199), SortedValues.truncate("a".repeat(199) + "\u00e9", max));
        // a cut landing on a space or dot leaves no trailing one
        String spaced = "a".repeat(max - 1) + " bbbb";
        assertEquals("a".repeat(max - 1), SortedValues.clean(spaced, U));
    }

    @Test
    void windowsReservedNamesAreMadeSafe() {
        assertEquals("CON_", SortedValues.clean("CON", U));
        assertEquals("nul_", SortedValues.clean("nul", U));
        assertEquals("Aux_", SortedValues.clean("Aux", U));
        assertEquals("PRN_", SortedValues.clean("PRN", U));
        assertEquals("COM1_", SortedValues.clean("COM1", U));
        assertEquals("lpt9_", SortedValues.clean("lpt9", U));
        assertEquals("NUL_.txt", SortedValues.clean("NUL.txt", U));
        assertEquals("con_.tar.gz", SortedValues.clean("con.tar.gz", U));
        // not reserved
        assertEquals("CONcrete", SortedValues.clean("CONcrete", U));
        assertEquals("COM0", SortedValues.clean("COM0", U));
        assertEquals("COM10", SortedValues.clean("COM10", U));
        assertEquals("Console", SortedValues.clean("Console", U));
        assertEquals("CON_", SortedValues.cleanUnknown("CON"));
    }

    @Test
    void unknownSettingIsCleaned() {
        assertEquals("Unknown", SortedValues.cleanUnknown(null));
        assertEquals("Unknown", SortedValues.cleanUnknown("  "));
        assertEquals("Unknown", SortedValues.cleanUnknown("../"));
        assertEquals("_UNKNOWN_", SortedValues.cleanUnknown("_UNKNOWN_"));
        assertEquals("No-Tag", SortedValues.cleanUnknown("No/Tag"));
    }

    @Test
    void yearExtraction() {
        assertEquals("2024", SortedValues.year("2024"));
        assertEquals("2024", SortedValues.year("2024-05-01"));
        assertEquals("1999", SortedValues.year(" (1999) "));
        assertNull(SortedValues.year("20245"));
        assertNull(SortedValues.year("99"));
        assertNull(SortedValues.year(""));
        assertNull(SortedValues.year(null));
    }

    @Test
    void valuesDeduplicatedCappedAndUnknown() {
        assertEquals(List.of("German", "English"),
                SortedValues.values(Arrays.asList("German", " German ", null, "", "English"), U));
        assertEquals(List.of(U), SortedValues.values(Arrays.asList(null, "  "), U));
        assertEquals(List.of(U), SortedValues.values(List.of(), U));
        assertEquals(List.of(U), SortedValues.values(null, U));
        assertEquals(SortedValues.MAX_VALUES,
                SortedValues.values(List.of("a", "b", "c", "d", "e", "f", "g"), U).size());
    }

    @Test
    void baseDir() {
        assertEquals("/MP3/SORTED/BY-GENRE", SortedValues.baseDir(" /MP3/SORTED/BY-GENRE/ "));
        assertNull(SortedValues.baseDir("%"));
        assertNull(SortedValues.baseDir(""));
        assertNull(SortedValues.baseDir(null));
        assertNull(SortedValues.baseDir("/"));
        assertNull(SortedValues.baseDir("MP3/SORTED"));
        assertNull(SortedValues.baseDir("/MP3/../SORTED"));
        assertNull(SortedValues.baseDir("/MP3//SORTED"));
    }

    @Test
    void linkPathPerSortBy() {
        String pattern = "${dirname}";
        String rel = "Artist-Album-2024-GRP";
        assertEquals("/MP3/SORTED/BY-GENRE/Techno/" + rel,
                SortedValues.linkPath("/MP3/SORTED/BY-GENRE", SortedValues.clean("Techno", U), pattern, rel, "MP3"));
        assertEquals("/MP3/SORTED/BY-YEAR/2024/" + rel,
                SortedValues.linkPath("/MP3/SORTED/BY-YEAR", SortedValues.clean(SortedValues.year("2024-01-02"), U), pattern, rel, "MP3"));
        assertEquals("/MP3/SORTED/BY-ARTIST/AC-DC/" + rel,
                SortedValues.linkPath("/MP3/SORTED/BY-ARTIST", SortedValues.clean("AC/DC", U), pattern, rel, "MP3"));
        assertEquals("/MP3/SORTED/BY-LANGUAGE/Unknown/MP3-" + rel,
                SortedValues.linkPath("/MP3/SORTED/BY-LANGUAGE", SortedValues.clean(null, U), "${section}-${dirname}", rel, "MP3"));
    }

    @Test
    void targetsAndRetarget() {
        assertTrue(SortedValues.targets("/MP3/1210/Rel", "/MP3/1210/Rel"));
        assertTrue(SortedValues.targets("/MP3/1210/Rel", "/MP3/1210"));
        assertFalse(SortedValues.targets("/MP3/1210/Rel2", "/MP3/1210/Rel"));
        assertEquals("/ARCHIVE/MP3/Rel", SortedValues.retarget("/MP3/1210/Rel", "/MP3/1210/Rel", "/ARCHIVE/MP3/Rel"));
        assertEquals("/MP3/2025-12/Rel", SortedValues.retarget("/MP3/1210/Rel", "/MP3/1210", "/MP3/2025-12"));
        assertNull(SortedValues.retarget("/MP3/1210/Rel2", "/MP3/1210/Rel", "/x"));
    }

    @Test
    void nukeDetection() {
        String p = "[NUKED]-";
        assertTrue(SortedValues.isNuke("Rel", "[NUKED]-Rel", p));
        assertFalse(SortedValues.isNuke("[NUKED]-Rel", "Rel", p));
        assertFalse(SortedValues.isNuke("Rel", "Rel2", p));
        assertFalse(SortedValues.isNuke("[NUKED]-Rel", "[NUKED]-Rel2", p));
    }
}
