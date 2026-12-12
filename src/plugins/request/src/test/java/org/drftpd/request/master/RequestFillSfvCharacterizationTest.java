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
package org.drftpd.request.master;

import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins the SITE REQFILLED rules of #686 (reqfilled.credit=uploaders) for an SFV uploaded by the user who
 * also uploaded its files, going through {@link RequestFill#countSfv} like {@link ZipscriptSfvDir} does.
 * These must not change when SFV files of other uploaders are ignored.
 */
public class RequestFillSfvCharacterizationTest {

    private static final long MIN = RequestSettings.DEFAULT_FILL_MIN_SIZE;
    private static final String DIR = "/REQUESTS/REQUEST-by.bob-x";

    /**
     * A file of DIR, as the VFS lists it to the request plugin and to the SFV check.
     */
    private record F(String name, String owner, long size, long crc) {
    }

    private static Map<String, Long> entries(Object... nameCrc) {
        Map<String, Long> entries = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < nameCrc.length; i += 2) {
            entries.put((String) nameCrc[i], (Long) nameCrc[i + 1]);
        }
        return entries;
    }

    private static RequestFill.Dir dir(Map<String, Long> entries, List<F> files) {
        return new RequestFill.Dir() {
            @Override
            public RequestFill.SfvCount sfv() {
                if (entries == null) {
                    return null;
                }
                List<RequestFill.DirFile> dirFiles = new ArrayList<>();
                for (F f : files) {
                    dirFiles.add(new RequestFill.DirFile(f.name(), f.size(), false, f.crc()));
                }
                return RequestFill.countSfv(entries, dirFiles);
            }

            @Override
            public Collection<RequestFill.Dir> children() {
                return List.of();
            }

            @Override
            public String path() {
                return DIR;
            }
        };
    }

    private static RequestFill.Decision decide(Map<String, Long> entries, boolean override, F... files) {
        List<F> list = List.of(files);
        List<RequestFill.CountedFile> counted = new ArrayList<>();
        for (F f : list) {
            counted.add(new RequestFill.CountedFile(DIR + "/" + f.name(), f.owner(), f.size()));
        }
        return RequestFill.decide(counted, () -> RequestFill.completeness(dir(entries, list)), MIN, override,
                name -> true);
    }

    @Test
    public void completeSfvOfTheUploaderCountsOnlyListedFiles() {
        RequestFill.Decision d = decide(entries("a.rar", 1L, "a.r00", 2L), false,
                new F("a.sfv", "carol", 100, 9L), new F("a.rar", "carol", MIN, 1L), new F("a.r00", "carol", MIN, 2L),
                new F("x.nfo", "mallory", MIN * 10, 3L));
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(RequestFill.SfvState.COMPLETE, d.completeness().state());
        assertEquals(List.of("carol"), d.credited());
        assertEquals(MIN * 2, d.total());
    }

    @Test
    public void incompleteSfvOfTheUploaderIsRefused() {
        RequestFill.Decision d = decide(entries("a.rar", 1L, "a.r00", 2L), false,
                new F("a.sfv", "carol", 100, 9L), new F("a.rar", "carol", MIN * 5, 1L));
        assertEquals(RequestFill.Status.INCOMPLETE, d.status());
        assertEquals(DIR, d.completeness().dir());
        assertEquals(1, d.completeness().present());
        assertEquals(2, d.completeness().total());
    }

    @Test
    public void incompleteSfvIsForcedByOverrideAndOnlyListedFilesCount() {
        RequestFill.Decision d = decide(entries("a.rar", 1L, "a.r00", 2L), true,
                new F("a.sfv", "carol", 100, 9L), new F("a.rar", "carol", MIN, 1L), new F("j.bin", "eve", MIN, 4L));
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(List.of("carol"), d.credited());
        assertEquals(MIN, d.total());
    }

    @Test
    public void listedFilesMustReachMinsize() {
        RequestFill.Decision d = decide(entries("a.rar", 1L), false,
                new F("a.sfv", "carol", 100, 9L), new F("a.rar", "carol", MIN - 1, 1L), new F("b.mkv", "carol", MIN, 5L));
        assertEquals(RequestFill.Status.TOO_SMALL, d.status());
    }

    @Test
    public void withoutSfvAllFilesCount() {
        RequestFill.Decision d = decide(null, false, new F("a.rar", "carol", MIN, 1L), new F("b.rar", "dave", MIN, 2L),
                new F("c.rar", "eve", MIN - 1, 3L));
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(RequestFill.Completeness.NO_SFV, d.completeness());
        assertEquals(List.of("carol", "dave"), d.credited());
        assertEquals(MIN * 3 - 1, d.total());
        assertEquals(RequestFill.Status.TOO_SMALL, decide(null, false, new F("a.rar", "carol", MIN - 1, 1L)).status());
    }
}
