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
package org.drftpd.rulescheck.master.rules;

import org.drftpd.rulescheck.master.rules.ParsedName.Anchor;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class NameParserTest {

    private static final Vocabulary VOCABULARY = new Vocabulary();

    static {
        VOCABULARY.add("source", List.of("WEB", "WEB-DL", "BluRay"));
        VOCABULARY.add("resolution", List.of("720p", "1080p"));
        VOCABULARY.add("codec", List.of("H.264", "H", "x264"));
        VOCABULARY.add("audio", List.of("DDP5.1", "WEB"));
    }

    private static ParsedName parse(String name, Anchor anchor) {
        return NameParser.parse(name, anchor, VOCABULARY, 2027);
    }

    private static String tags(ParsedName name) {
        return name.tags().stream().map(t -> t.text() + "=" + (t.wordClass() == null ? "?" : t.wordClass()))
                .collect(Collectors.joining(" "));
    }

    @TestFactory
    Stream<DynamicTest> episodeAnchor() {
        return TestTable.of(c -> episodeAnchor(c[0], c[1], c[2]),
            "Some.Show.S01E02.1080p.WEB.x264-GRP       | Some.Show | 1080p=resolution WEB=source x264=codec",
            "The.Web.S01E02E03.720p-GRP                | The.Web   | 720p=resolution",
            "Show.s01e02-e03.720p-GRP                  | Show      | 720p=resolution",
            "Show.S2026E12.720p-GRP                    | Show      | 720p=resolution",
            "Show.S01.720p-GRP                         | Show      | 720p=resolution",
            "Show.1x02.720p-GRP                        | Show      | 720p=resolution",
            "Late.Show.2026.12.18.Guest.720p-GRP       | Late.Show | Guest=? 720p=resolution",
            "Show_S01E02_1080p_WEB-DL_DDP5.1_H.264-GRP | Show      | 1080p=resolution WEB-DL=source DDP5.1=audio H.264=codec");
    }

    private static void episodeAnchor(String name, String title, String tags) {
        ParsedName parsed = parse(name, Anchor.EPISODE);
        assertTrue(parsed.anchorFound());
        assertEquals(title, parsed.title());
        assertEquals(tags, tags(parsed));
        assertEquals("GRP", parsed.group());
    }

    @TestFactory
    Stream<DynamicTest> yearAnchor() {
        return TestTable.of(c -> yearAnchor(c[0], c[1], c[2]),
            "A.Movie.1999.1080p-GRP          | A.Movie           | 1080p=resolution",
            "Blade.Runner.2049.2017.720p-GRP | Blade.Runner.2049 | 720p=resolution",
            "1917.2019.720p-GRP              | 1917              | 720p=resolution",
            "The.Web.2019.1080p-GRP          | The.Web           | 1080p=resolution",
            "A.Movie.1999-GRP                | A.Movie           | ''");
    }

    private static void yearAnchor(String name, String title, String tags) {
        ParsedName parsed = parse(name, Anchor.YEAR);
        assertTrue(parsed.anchorFound());
        assertEquals(title, parsed.title());
        assertEquals(tags, tags(parsed));
    }

    @Test
    void anchorNotFound() {
        for (Anchor anchor : List.of(Anchor.EPISODE, Anchor.YEAR)) {
            ParsedName parsed = parse("Some.Thing.1080p.WEB-GRP", anchor);
            assertFalse(parsed.anchorFound());
            assertEquals(List.of(), parsed.tags());
        }
        assertFalse(parse("Movie.2099.1080p-GRP", Anchor.YEAR).anchorFound(), "2099 is not a year yet");
        assertTrue(parse("Some.Thing.1080p-GRP", Anchor.NONE).anchorFound());
    }

    @TestFactory
    Stream<DynamicTest> group() {
        return TestTable.of(c -> group(c[0], c[1]),
            "Show.S01E02.WEB-DL-GRP | GRP",
            "Show.S01E02.WEB-DL     | -",
            "Show.S01E02.BD-DL      | DL",
            "Show.S01E02.720p       | -",
            "Show-S01E02.720p       | -",
            "Show.S01E02-           | -",
            "-GRP                   | -");
    }

    private static void group(String name, String group) {
        assertEquals(group, parse(name, Anchor.NONE).group());
    }

    @Test
    void oddNames() {
        for (String name : List.of("", ".", "...", "-", "_-_", "S01")) {
            for (Anchor anchor : Anchor.values()) {
                assertDoesNotThrow(() -> parse(name, anchor), name);
            }
        }
    }
}
