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
package org.drftpd.archive.master.archivetypes;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class ArchiveTypeDestinationTest {

    private static String resolve(String template, String name) {
        return ArchiveType.resolveRlsDestination(template, name, ArchiveType.DEFAULT_RLS_REGEX);
    }

    private static final String RLS = "Some.Show.S01E02.720p.HDTV.x264-GRP";

    @Test
    void episodeIsSubstituted() {
        assertEquals("Some.Show/S01/E02", resolve("${rls}/S${season}/E${episode}", RLS));
    }

    @Test
    void singleDigitEpisodeIsPadded() {
        assertEquals("E05", resolve("E${episode}", "Some.Show.S1E5.720p-GRP"));
    }

    @Test
    void episodeUnresolvedGivesUnknown() {
        assertEquals("UNKNOWN", resolve("E${episode}", "Some.Movie.2020.1080p-GRP"));
    }

    @Test
    void rlsAndSeasonAreSubstituted() {
        assertEquals("Some.Show/Season.01", resolve("${rls}/Season.${season}", RLS));
    }

    @Test
    void rlsUnresolvedGivesUnknown() {
        assertEquals("UNKNOWN", resolve("${rls}", "Some.Anime.E01.720p-GRP"));
    }

    @Test
    void regexVariableIsSubstituted() {
        assertEquals("2010-12", resolve("2010-${regex:(\\d\\d).*}", "12.foo-GRP"));
    }

    @Test
    void regexVariableUnmatchedGivesUnknown() {
        assertEquals("UNKNOWN", resolve("${regex:(\\d\\d).*}", "foo-GRP"));
    }

    @Test
    void customRlsRegexHandlesAnimeNames() {
        assertEquals("Some.Anime", ArchiveType.resolveRlsDestination("${rls}", "Some.Anime.E01.720p-GRP", "(?i)(.*)(\\.|-|_)E\\d.*"));
    }

    @Test
    void customRlsRegexHandlesDatedNames() {
        assertEquals("Some.Show", ArchiveType.resolveRlsDestination("${rls}", "Some.Show.2023-11-11.720p-GRP", "(.*?)\\.\\d{4}-\\d\\d-\\d\\d.*"));
    }

    @Test
    void dollarInReleaseNameIsKept() {
        assertEquals("Some$1.Show/S01", resolve("${rls}/S${season}", "Some$1.Show.S01E02.720p-GRP"));
    }

    @Test
    void backslashInReleaseNameIsKept() {
        assertEquals("Some\\Show/S01", resolve("${rls}/S${season}", "Some\\Show.S01E02.720p-GRP"));
    }

    @Test
    void dollarAndBackslashInRegexVariableAreKept() {
        assertEquals("a$b\\c", resolve("${regex:(.*)-GRP}", "a$b\\c-GRP"));
    }
}
