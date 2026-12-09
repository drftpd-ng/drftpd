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

import org.drftpd.links.master.LinkConfigException;
import org.drftpd.zipscript.common.flac.VorbisTag;
import org.drftpd.zipscript.common.mp3.ID3Tag;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

public class SortedConfigTest {

    private static Properties entry(String sortby) {
        Properties p = new Properties();
        p.setProperty("1.type", "SORTED");
        if (sortby != null) {
            p.setProperty("1.sortby", sortby);
        }
        p.setProperty("1.dirname", "/SORTED/BY-X");
        p.setProperty("1.section", "*");
        p.setProperty("1.linkname", "${dirname}");
        return p;
    }

    @Test
    void validSortByValues() {
        assertEquals(SortBy.GENRE, new Sorted(entry("genre"), 1, "sorted").getSortBy());
        assertEquals(SortBy.YEAR, new Sorted(entry(" YEAR "), 1, "sorted").getSortBy());
        assertEquals(SortBy.ARTIST, new Sorted(entry("Artist"), 1, "sorted").getSortBy());
        assertEquals(SortBy.LANGUAGE, new Sorted(entry("language"), 1, "sorted").getSortBy());
    }

    @Test
    void invalidSortByIsRejectedWithAMessage() {
        LinkConfigException e = assertThrows(LinkConfigException.class, () -> new Sorted(entry("group"), 1, "sorted"));
        assertTrue(e.getMessage().contains("1.sortby='group'"), e.getMessage());
        assertThrows(LinkConfigException.class, () -> new Sorted(entry(null), 1, "sorted"));
        assertThrows(LinkConfigException.class, () -> new Sorted(entry(""), 1, "sorted"));
        assertThrows(LinkConfigException.class, () -> new Sorted(entry("genre,year"), 1, "sorted"));
    }

    @Test
    void invalidDirnameIsRejected() {
        for (String dirname : new String[]{"%", "", "/", "SORTED", "/MP3/../x"}) {
            Properties p = entry("genre");
            p.setProperty("1.dirname", dirname);
            assertThrows(LinkConfigException.class, () -> new Sorted(p, 1, "sorted"), dirname);
        }
        Properties p = entry("genre");
        p.remove("1.dirname");
        assertThrows(LinkConfigException.class, () -> new Sorted(p, 1, "sorted"));
    }

    @Test
    void invalidSubdirsRegexIsRejected() {
        Properties p = entry("genre");
        p.setProperty("1.subdirs", "(");
        assertThrows(LinkConfigException.class, () -> new Sorted(p, 1, "sorted"));
    }

    @Test
    void defaultsAndOptionalKeys() {
        Sorted s = new Sorted(entry("genre"), 1, "sorted");
        assertEquals("/SORTED/BY-X", s.getBaseDir());
        assertEquals("/SORTED/BY-X", s.getDirName(null));
        assertEquals("Unknown", s.getUnknown());

        Properties p = entry("genre");
        p.setProperty("1.unknown", "_NO/TAG_");
        assertEquals("_NO-TAG_", new Sorted(p, 1, "sorted").getUnknown());
    }

    @Test
    void releasePathMapsSubdirsToTheirRelease() {
        Sorted s = new Sorted(entry("language"), 1, "sorted");
        assertEquals("/MP3/Rel", s.releasePath("/MP3/Rel/Sample"));
        assertEquals("/MP3/Rel", s.releasePath("/MP3/Rel/CD1"));
        assertEquals("/MP3/Rel", s.releasePath("/MP3/Rel/disc12"));
        assertEquals("/MP3/Rel", s.releasePath("/MP3/Rel"));
        assertEquals("/MP3/Rel/Covers", s.releasePath("/MP3/Rel/Covers"));

        Properties p = entry("language");
        p.setProperty("1.subdirs", "(?i)proof");
        Sorted custom = new Sorted(p, 1, "sorted");
        assertEquals("/MP3/Rel", custom.releasePath("/MP3/Rel/Proof"));
        assertEquals("/MP3/Rel/Sample", custom.releasePath("/MP3/Rel/Sample"));
    }

    @Test
    void tagValuesPerSortBy() {
        ID3Tag id3 = new ID3Tag();
        id3.setArtist("AC/DC");
        id3.setYear("1980");
        id3.setGenre((byte) 17); // Rock
        assertEquals("Rock", Sorted.tagValue(SortBy.GENRE, id3));
        assertEquals("1980", Sorted.tagValue(SortBy.YEAR, id3));
        assertEquals("AC/DC", Sorted.tagValue(SortBy.ARTIST, id3));
        assertNull(Sorted.tagValue(SortBy.GENRE, (ID3Tag) null));

        VorbisTag vorbis = new VorbisTag();
        vorbis.setGenre("Electronic");
        vorbis.setYear("2024-03-15");
        vorbis.setArtist("Daft Punk");
        assertEquals("Electronic", Sorted.tagValue(SortBy.GENRE, vorbis));
        assertEquals("2024", Sorted.tagValue(SortBy.YEAR, vorbis));
        assertEquals("Daft Punk", Sorted.tagValue(SortBy.ARTIST, vorbis));
        assertNull(Sorted.tagValue(SortBy.YEAR, new VorbisTag()));
    }

    @Test
    void languageNamesFromMediaInfo() {
        assertEquals(List.of("German", "English"),
                SortedMediaInfo.languageNames(Arrays.asList("German", "de", "ger", null, " ", "English (US)")));
        assertEquals(List.of("Klingonese"), SortedMediaInfo.languageNames(List.of("Klingonese")));
        assertEquals(List.of(), SortedMediaInfo.languageNames(null));
        // no language at all ends in the unknown bucket
        assertEquals(List.of("Unknown"),
                SortedValues.values(SortedMediaInfo.languageNames(Arrays.asList(null, "")), "Unknown"));
    }

    @Test
    void indexFindsLinksForDeleteAndMove() {
        SortedIndex index = new SortedIndex();
        index.put("/S/Rock/Rel", "/MP3/1210/Rel");
        index.put("/S/Pop/Rel", "/MP3/1210/Rel");
        index.put("/S/Rock/Rel2", "/MP3/1210/Rel2");
        index.put("/S/Rock/Other", "/MP3/1211/Other");

        assertEquals(2, index.linksTo("/MP3/1210/Rel").size());
        // exact release: not Rel2
        assertEquals(Map.of("/S/Rock/Rel", "/MP3/1210/Rel", "/S/Pop/Rel", "/MP3/1210/Rel"),
                index.linksUnder("/MP3/1210/Rel"));
        // parent directory (dated dir wiped or renamed): everything inside
        assertEquals(3, index.linksUnder("/MP3/1210").size());
        assertTrue(index.linksUnder("/MP3/121").isEmpty());

        // a link re-pointed to another release (same link name) leaves the old target
        index.put("/S/Rock/Rel", "/FLAC/Rel");
        assertEquals(List.of("/S/Pop/Rel"), index.linksTo("/MP3/1210/Rel"));

        index.remove("/S/Pop/Rel");
        assertTrue(index.linksTo("/MP3/1210/Rel").isEmpty());
        assertEquals(3, index.size());
    }

    @Test
    void valueDirsDifferingByCaseAreOne() {
        SortedIndex index = new SortedIndex();
        assertEquals("Rock", index.valueDir("Rock"));
        assertEquals("Rock", index.valueDir("rock"));
        assertEquals("Rock", index.valueDir("ROCK"));
        assertEquals("Pop", index.valueDir("Pop"));
        assertEquals("/S/Rock/Rel", SortedValues.linkPath("/S", index.valueDir(SortedValues.clean("rock", "Unknown")), "${dirname}", "Rel", "MP3"));
    }

    @Test
    void unicodeCaseAndNormalisationAreMatched() {
        SortedIndex index = new SortedIndex();
        assertEquals("Électro", index.valueDir("Électro"));
        assertEquals("Électro", index.valueDir("électro"));
        assertEquals("Électro", index.valueDir("ÉLECTRO"));
        // decomposed e + combining acute
        assertEquals("Électro", index.valueDir("électro"));
        assertEquals(SortedValues.foldKey("Électro"), SortedValues.foldKey("ÉLECTRO"));
        assertNotEquals("Électro", index.valueDir("Electro"));
    }

    @Test
    void removedValueDirFreesItsSpelling() {
        SortedIndex index = new SortedIndex();
        index.valueDir("Rock");
        index.removeValueDir("rock"); // not the recorded spelling: kept
        assertEquals("Rock", index.valueDir("ROCK"));
        index.removeValueDir("Rock");
        assertEquals("rock", index.valueDir("rock"));
    }

    private static Sorted withSections(Properties p, Map<String, String> bases) {
        return new Sorted(p, 1, "sorted", names -> {
            Map<String, String> result = new LinkedHashMap<>();
            if (names.isEmpty()) {
                result.putAll(bases);
            }
            for (String name : names) {
                if (!bases.containsKey(name)) {
                    throw new LinkConfigException("unknown section '" + name + "'");
                }
                result.put(name, bases.get(name));
            }
            return result;
        });
    }

    @Test
    void sectionListIsParsed() {
        assertEquals(List.of("MP3", "FLAC"), Sorted.parseSections(" MP3, FLAC ,,MP3"));
        assertEquals(List.of(), Sorted.parseSections("*"));
        assertEquals(List.of(), Sorted.parseSections(""));
        assertEquals(List.of(), Sorted.parseSections(null));

        Properties p = entry("genre");
        p.setProperty("1.section", "MP3,FLAC");
        assertNotNull(withSections(p, Map.of("MP3", "/MP3", "FLAC", "/FLAC")));
        p.setProperty("1.section", "MP3,NOPE");
        LinkConfigException e = assertThrows(LinkConfigException.class, () -> withSections(p, Map.of("MP3", "/MP3")));
        assertTrue(e.getMessage().contains("NOPE"), e.getMessage());
    }

    @Test
    void baseInsideItsOwnSectionIsRejected() {
        Map<String, String> bases = Map.of("MP3", "/MP3", "FLAC", "/FLAC", "TV", "/TV");
        Properties p = entry("genre");
        p.setProperty("1.section", "MP3,FLAC");
        p.setProperty("1.dirname", "/MP3/SORTED/BY-GENRE");
        LinkConfigException e = assertThrows(LinkConfigException.class, () -> withSections(p, bases));
        assertTrue(e.getMessage().contains("inside section MP3"), e.getMessage());
        p.setProperty("1.dirname", "/flac/sorted");
        assertThrows(LinkConfigException.class, () -> withSections(p, bases));
        // inside another section than its own: allowed
        p.setProperty("1.dirname", "/TV/SORTED");
        assertNotNull(withSections(p, bases));
        p.setProperty("1.dirname", "/SORTED/BY-GENRE");
        assertNotNull(withSections(p, bases));
        // "*": every section is its own
        p.setProperty("1.section", "*");
        p.setProperty("1.dirname", "/TV/SORTED");
        assertThrows(LinkConfigException.class, () -> withSections(p, bases));
        // a section named like a prefix does not count
        assertNull(Sorted.sectionContaining("/MP3X/SORTED", Map.of("MP3", "/MP3")));
        assertNull(Sorted.sectionContaining("/SORTED", Map.of("ROOT", "/")));
    }

    @Test
    void multiDiscReleaseReadsTagsFromCdDirs() {
        Map<String, List<String>> meta = new java.util.HashMap<>();
        meta.put("/MP3/Rel/CD2", List.of("Jazz"));
        meta.put("/MP3/Rel/CD1", List.of("Rock"));
        java.util.regex.Pattern subdirs = java.util.regex.Pattern.compile(Sorted.DEFAULT_SUBDIRS);
        // CD1 only has it: read from CD1, first in name order, Covers ignored
        assertEquals(List.of("Rock"), Sorted.readWithSubdirs("/MP3/Rel", List.of("Covers", "CD2", "CD1"), subdirs, meta::get));
        meta.put("/MP3/Rel/Covers", List.of("Nope"));
        assertEquals(List.of("Rock"), Sorted.readWithSubdirs("/MP3/Rel", List.of("Covers", "CD2", "CD1"), subdirs, meta::get));
        // the release's own info wins
        meta.put("/MP3/Rel", List.of("Pop"));
        assertEquals(List.of("Pop"), Sorted.readWithSubdirs("/MP3/Rel", List.of("CD1"), subdirs, meta::get));
        // nothing anywhere: no metadata yet
        assertNull(Sorted.readWithSubdirs("/MP3/Other", List.of("CD1", "Sample"), subdirs, meta::get));
    }
}
