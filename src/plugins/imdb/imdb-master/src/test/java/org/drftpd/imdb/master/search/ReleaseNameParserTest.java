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
package org.drftpd.imdb.master.search;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class ReleaseNameParserTest {
    private static final int MAX_YEAR = 2027;

    private final ReleaseNameParser parser = new ReleaseNameParser(List.of(), List.of(), MAX_YEAR);

    /** name, expected title, expected year (null = none) */
    private static final Object[][] TABLE = {
            {"The.Matrix.1999.REMASTERED.1080p.BluRay.x264-GROUP", "The Matrix", 1999},
            {"Blade.Runner.2049.2017.2160p.UHD.BluRay.x265-GRP", "Blade Runner 2049", 2017},
            {"1917.2019.1080p.WEB-DL.H264-GRP", "1917", 2019},
            {"2001.A.Space.Odyssey.1968.1080p.BluRay.x264-GRP", "2001 A Space Odyssey", 1968},
            {"1917.1080p.BluRay.x264-GRP", "1917", null},
            {"Inception.1080p.BluRay.x264-GRP", "Inception", null},
            {"Le.Fabuleux.Destin.d.Amelie.Poulain.2001.FRENCH.1080p.BluRay.x264-GRP", "Le Fabuleux Destin d Amelie Poulain", 2001},
            {"Das.Boot.1981.GERMAN.DC.720p.BluRay.x264-GRP", "Das Boot", 1981},
            {"Step.Up.3D.2010.1080p.BluRay.x264-GRP", "Step Up 3D", 2010},
            {"Some_Movie_2015_PROPER_720p_HDTV_x264-GRP", "Some Movie", 2015},
            {"Movie.Title.2020.INTERNAL.LIMITED.1080p.WEB.H264-GRP", "Movie Title", 2020},
            {"Schindlers.List.1993.1080p.BluRay.x264-GRP", "Schindlers List", 1993},
            {"Movie.2024.2160p.WEB-DL.DDP5.1.HDR.HEVC-GRP", "Movie", 2024},
            {"Fast.and.Furious.2009.EXTENDED.1080p.BluRay.x264-GRP", "Fast and Furious", 2009},
    };

    @Test
    void parsesTable() {
        List<String> errors = new ArrayList<>();
        for (Object[] row : TABLE) {
            Optional<ParsedRelease> parsed = parser.parse((String) row[0]);
            if (parsed.isEmpty()) {
                errors.add(row[0] + ": not parsed");
                continue;
            }
            if (!row[1].equals(parsed.get().title()) || !java.util.Objects.equals(row[2], parsed.get().year())) {
                errors.add(row[0] + ": got '" + parsed.get().title() + "' " + parsed.get().year());
            }
        }
        if (!errors.isEmpty()) {
            fail(String.join("\n", errors));
        }
    }

    @Test
    void readsGroup() {
        assertEquals("GROUP", parser.parse("The.Matrix.1999.1080p.BluRay.x264-GROUP").orElseThrow().group());
    }

    @Test
    void skipsTvNames() {
        String[] tv = {
                "Show.Name.S01E02.720p.HDTV.x264-GRP",
                "Show.Name.S01.1080p.WEB.H264-GRP",
                "Show.Name.S01E01E02.1080p.WEB.H264-GRP",
                "Show.Name.1x02.HDTV.XviD-GRP",
                "Show.Name.2024.01.31.720p.WEB.H264-GRP",
        };
        for (String name : tv) {
            assertTrue(parser.parse(name).isEmpty(), name);
        }
    }

    @Test
    void skipsNamesWithoutYearOrTag() {
        assertTrue(parser.parse("Some.Random.Directory-GRP").isEmpty());
        assertTrue(parser.parse("").isEmpty());
        assertTrue(parser.parse(null).isEmpty());
    }

    @Test
    void yearAfterNextYearIsPartOfTitle() {
        // 2049 > MAX_YEAR, so it can only be a title word
        assertEquals("Blade Runner 2049", parser.parse("Blade.Runner.2049.1080p.BluRay.x264-GRP").orElseThrow().title());
    }

    @Test
    void extraTagsEndTheTitle() {
        ReleaseNameParser withTag = new ReleaseNameParser(List.of(Pattern.compile("(?i)(?:mycustomtag)")), List.of(), MAX_YEAR);
        ParsedRelease r = withTag.parse("Some.Movie.MYCUSTOMTAG.x264-GRP").orElseThrow();
        assertEquals("Some Movie", r.title());
        assertEquals(null, r.year());
    }

    @Test
    void filtersRemoveWords() {
        ReleaseNameParser filtered = new ReleaseNameParser(List.of(), List.of("Directors"), MAX_YEAR);
        assertEquals("Some Movie", filtered.parse("Some.Movie.Directors.2010.1080p.BluRay.x264-GRP").orElseThrow().title());
    }
}
