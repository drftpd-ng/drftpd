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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SITE REQFILLED only trusts an SFV whose uploader also uploaded most of the release: the zipscript refuses a
 * second .sfv in a directory and the request directories are not sfv-first, so whoever uploads the first .sfv
 * would otherwise decide whether the request can be filled and who gets the credit.
 */
public class RequestFillSfvTrustTest {

    private static final long MIN = RequestSettings.DEFAULT_FILL_MIN_SIZE;
    private static final String DIR = "/REQUESTS/REQUEST-by.bob-x";

    /**
     * A file of a directory: name, owner (may be null), size, CRC.
     */
    private record F(String name, String owner, long size, long crc) {
    }

    /**
     * A directory: its files, the SFV entries (null: no .sfv) and the owner of its .sfv file.
     */
    private record D(String path, Map<String, Long> entries, String sfvOwner, List<F> files, List<D> children)
            implements RequestFill.Dir {
        @Override
        public RequestFill.SfvCount sfv() {
            if (entries == null) {
                return null;
            }
            List<RequestFill.DirFile> dirFiles = new ArrayList<>();
            for (F f : files) {
                dirFiles.add(new RequestFill.DirFile(f.name(), f.size(), false, f.crc(), f.owner()));
            }
            return RequestFill.countSfv(entries, dirFiles, sfvOwner);
        }

        void counted(List<RequestFill.CountedFile> out) {
            for (F f : files) {
                out.add(new RequestFill.CountedFile(RequestFill.join(path, f.name()), f.owner(), f.size()));
            }
            for (D child : children) {
                child.counted(out);
            }
        }
    }

    private static Map<String, Long> entries(Object... nameCrc) {
        Map<String, Long> entries = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < nameCrc.length; i += 2) {
            entries.put((String) nameCrc[i], (Long) nameCrc[i + 1]);
        }
        return entries;
    }

    private static D dir(String path, Map<String, Long> entries, String sfvOwner, List<F> files, D... children) {
        return new D(path, entries, sfvOwner, files, List.of(children));
    }

    private static RequestFill.Decision decide(D root, boolean override) {
        List<RequestFill.CountedFile> counted = new ArrayList<>();
        root.counted(counted);
        return RequestFill.decide(counted, () -> RequestFill.completeness(root), MIN, override, name -> true);
    }

    private static RequestFill.Decision decide(D root) {
        return decide(root, false);
    }

    private static List<F> release(String owner, long size) {
        return List.of(new F("r01.rar", owner, size, 1L), new F("r02.rar", owner, size, 2L),
                new F("r03.rar", owner, size, 3L));
    }

    private static List<F> with(List<F> files, F... more) {
        List<F> all = new ArrayList<>(files);
        all.addAll(List.of(more));
        return all;
    }

    // --- an SFV that is not trusted is ignored

    @Test
    public void fakeSfvOfANonUploaderListingMissingFilesDoesNotBlock() {
        D root = dir(DIR, entries("missing.rar", 0x1234L), "mallory",
                with(release("carol", MIN), new F("fake.sfv", "mallory", 30, 9L)));
        RequestFill.Decision d = decide(root);
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(List.of("carol"), d.credited());
        assertEquals(RequestFill.SfvState.NO_SFV, d.completeness().state());
        assertFalse(d.completeness().sfvOnly());
        assertEquals(List.of(new RequestFill.IgnoredSfv(DIR, RequestFill.SfvTrust.NOTHING_PRESENT)),
                d.completeness().ignored());
    }

    @Test
    public void sfvListingOnlyTheAttackersFileDoesNotStealTheCredit() {
        D root = dir(DIR, entries("m.bin", 7L), "mallory",
                with(release("carol", MIN * 10), new F("m.sfv", "mallory", 30, 9L), new F("m.bin", "mallory", MIN, 7L)));
        RequestFill.Decision d = decide(root);
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        // all the files count, as without an .sfv: carol uploaded the release
        assertEquals(List.of("carol", "mallory"), d.credited());
        assertEquals(List.of(new RequestFill.IgnoredSfv(DIR, RequestFill.SfvTrust.NOT_UPLOADER)),
                d.completeness().ignored());
    }

    @Test
    public void sfvListingOnlyTheAttackersSmallFileDoesNotBlock() {
        D root = dir(DIR, entries("m.nfo", 7L), "mallory",
                with(release("carol", MIN), new F("m.sfv", "mallory", 30, 9L), new F("m.nfo", "mallory", 100, 7L)));
        RequestFill.Decision d = decide(root);
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(List.of("carol"), d.credited());
    }

    @Test
    public void sfvListingTheAttackersFileAndMissingFilesDoesNotBlock() {
        D root = dir(DIR, entries("m.nfo", 7L, "x01.rar", 1L, "x02.rar", 2L), "mallory",
                with(release("carol", MIN), new F("m.sfv", "mallory", 30, 9L), new F("m.nfo", "mallory", 100, 7L)));
        RequestFill.Decision d = decide(root);
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(List.of("carol"), d.credited());
        assertEquals(RequestFill.SfvTrust.NOT_UPLOADER, d.completeness().ignored().get(0).reason());
    }

    @Test
    public void sfvWithWrongCrcsForTheFilesOfOthersDoesNotBlock() {
        // the files of carol are listed under their names with wrong CRCs: they still count against mallory
        D root = dir(DIR, entries("m.nfo", 7L, "r01.rar", 0xBADL, "r02.rar", 0xBADL, "r03.rar", 0xBADL), "mallory",
                with(release("carol", MIN), new F("m.sfv", "mallory", 30, 9L), new F("m.nfo", "mallory", 100, 7L)));
        RequestFill.Decision d = decide(root);
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(List.of("carol"), d.credited());
    }

    @Test
    public void sfvOfUnknownOwnerIsIgnored() {
        for (String owner : Arrays.asList(null, "", " ", RequestFill.UNKNOWN_OWNER)) {
            // even when the files are its own: an owner that cannot be known is never trusted
            D root = dir(DIR, entries("r01.rar", 1L, "r02.rar", 2L, "r03.rar", 3L, "r04.rar", 4L), owner,
                    with(release("carol", MIN), new F("a.sfv", owner, 30, 9L)));
            RequestFill.Decision d = decide(root);
            assertEquals(RequestFill.Status.ALLOWED, d.status(), String.valueOf(owner));
            assertEquals(List.of("carol"), d.credited(), String.valueOf(owner));
            assertEquals(List.of(new RequestFill.IgnoredSfv(DIR, RequestFill.SfvTrust.UNKNOWN_OWNER)),
                    d.completeness().ignored(), String.valueOf(owner));
        }
    }

    @Test
    public void ignoredSfvInOneDirectoryLeavesTheOthersAlone() {
        // CD1 is trusted and complete; the SFV of CD2 is ignored, CD2 is then like a directory without .sfv:
        // with a trusted SFV elsewhere, only the files listed in a trusted SFV count, as on 4.0.13
        D root = dir(DIR, null, null, List.of(),
                dir(DIR + "/CD1", entries("a.rar", 1L), "carol", List.of(new F("a.rar", "carol", MIN, 1L))),
                dir(DIR + "/CD2", entries("zz.rar", 5L), "mallory", List.of(new F("b.rar", "dave", MIN, 2L))));
        RequestFill.Decision d = decide(root);
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(RequestFill.SfvState.COMPLETE, d.completeness().state());
        assertEquals(List.of("carol"), d.credited());
        assertEquals(List.of(new RequestFill.IgnoredSfv(DIR + "/CD2", RequestFill.SfvTrust.NOTHING_PRESENT)),
                d.completeness().ignored());
    }

    // --- an SFV whose uploader uploaded most of the release is trusted, as on 4.0.13

    @Test
    public void sfvOwnerWithMoreThanHalfOfTheListedBytesIsTrusted() {
        Map<String, Long> e = entries("a.rar", 1L, "b.rar", 2L, "c.rar", 3L);
        List<F> files = List.of(new F("a.sfv", "carol", 30, 9L), new F("a.rar", "carol", 60, 1L),
                new F("b.rar", "dave", 40, 2L));
        // c.rar is missing: the trusted SFV refuses the fill
        RequestFill.Decision d = decide(dir(DIR, e, "carol", files));
        assertEquals(RequestFill.Status.INCOMPLETE, d.status());
        assertEquals(2, d.completeness().present());
        assertEquals(3, d.completeness().total());
        assertEquals(List.of(), d.completeness().ignored());
        // complete: only the listed files count
        d = decide(dir(DIR, e, "carol", with(files, new F("c.rar", "carol", MIN, 3L), new F("x.bin", "eve", MIN, 4L))));
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(List.of("carol"), d.credited());
        assertEquals(MIN + 100, d.total());
    }

    @Test
    public void halfOfTheBytesIsNotEnough() {
        assertEquals(RequestFill.SfvTrust.NOT_UPLOADER, RequestFill.sfvTrust(entries("a.rar", 1L, "b.rar", 2L),
                List.of(new RequestFill.DirFile("a.rar", 50, false, 1L, "carol"),
                        new RequestFill.DirFile("b.rar", 50, false, 2L, "dave")), "carol"));
        assertEquals(RequestFill.SfvTrust.TRUSTED, RequestFill.sfvTrust(entries("a.rar", 1L, "b.rar", 2L),
                List.of(new RequestFill.DirFile("a.rar", 51, false, 1L, "carol"),
                        new RequestFill.DirFile("b.rar", 50, false, 2L, "dave")), "carol"));
    }

    @Test
    public void unlistedFilesOfOthersCanOutweighTheSfvOwner() {
        // the files of the directory count too: most of the listed bytes is not enough
        assertEquals(RequestFill.SfvTrust.NOT_UPLOADER, RequestFill.sfvTrust(entries("a.rar", 1L),
                List.of(new RequestFill.DirFile("a.rar", 100, false, 1L, "carol"),
                        new RequestFill.DirFile("big.mkv", 100, false, 2L, "eve")), "carol"));
        assertEquals(RequestFill.SfvTrust.TRUSTED, RequestFill.sfvTrust(entries("a.rar", 1L),
                List.of(new RequestFill.DirFile("a.rar", 100, false, 1L, "carol"),
                        new RequestFill.DirFile("a.nfo", 99, false, 2L, "eve")), "carol"));
    }

    @Test
    public void emptyUploadingAndSfvFilesDoNotWeigh() {
        Map<String, Long> e = entries("a.rar", 1L, "b.rar", 2L, "c.rar", 3L);
        assertEquals(RequestFill.SfvTrust.TRUSTED, RequestFill.sfvTrust(e, List.of(
                new RequestFill.DirFile("a.rar", 10, false, 1L, "carol"),
                new RequestFill.DirFile("b.rar", MIN, true, 2L, "eve"),        // still uploading
                new RequestFill.DirFile("c.rar", 0, false, 0L, "eve"),         // empty
                new RequestFill.DirFile("other.sfv", MIN, false, 0L, "eve"),   // an .sfv
                new RequestFill.DirFile("a.sfv", 50, false, 0L, "carol")), "carol"));
        // nothing listed is there yet: not trusted, even for the owner of everything
        assertEquals(RequestFill.SfvTrust.NOTHING_PRESENT, RequestFill.sfvTrust(e, List.of(
                new RequestFill.DirFile("a.sfv", 50, false, 0L, "carol"),
                new RequestFill.DirFile("a.rar", MIN, true, 1L, "carol")), "carol"));
        // files with no known owner weigh against the .sfv owner
        assertEquals(RequestFill.SfvTrust.NOT_UPLOADER, RequestFill.sfvTrust(e, List.of(
                new RequestFill.DirFile("a.rar", 10, false, 1L, "carol"),
                new RequestFill.DirFile("b.rar", 10, false, 2L, null)), "carol"));
    }

    @Test
    public void overrideStillForcesATrustedIncompleteSfv() {
        RequestFill.Decision d = decide(dir(DIR, entries("a.rar", 1L, "b.rar", 2L), "carol",
                List.of(new F("a.sfv", "carol", 30, 9L), new F("a.rar", "carol", MIN, 1L))), true);
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(RequestFill.SfvState.INCOMPLETE, d.completeness().state());
        assertEquals(List.of("carol"), d.credited());
    }

    @Test
    public void emptyFilesOfTheSfvOwnerDoNotCount() {
        Map<String, Long> e = entries("a.rar", 1L, "b.rar", 2L, "c.rar", 3L);
        // the .sfv owner's 0-byte files are not bytes uploaded: eve's file outweighs carol's
        assertEquals(RequestFill.SfvTrust.NOT_UPLOADER, RequestFill.sfvTrust(e, List.of(
                new RequestFill.DirFile("a.rar", 0, false, 0L, "carol"),
                new RequestFill.DirFile("b.rar", 0, false, 0L, "carol"),
                new RequestFill.DirFile("c.rar", 10, false, 3L, "eve")), "carol"));
        // only 0-byte listed files: nothing listed is there
        assertEquals(RequestFill.SfvTrust.NOTHING_PRESENT, RequestFill.sfvTrust(e, List.of(
                new RequestFill.DirFile("a.rar", 0, false, 0L, "carol"),
                new RequestFill.DirFile("x.nfo", 10, false, 0L, "carol")), "carol"));
    }

    @Test
    public void filesWithNoOwnerCountInTheTotalsOnly() {
        Map<String, Long> e = entries("a.rar", 1L, "b.rar", 2L);
        // an unlisted file with no owner weighs in the directory total, never for the .sfv owner
        assertEquals(RequestFill.SfvTrust.NOT_UPLOADER, RequestFill.sfvTrust(e, List.of(
                new RequestFill.DirFile("a.rar", 10, false, 1L, "carol"),
                new RequestFill.DirFile("big.mkv", 10, false, 0L, null)), "carol"));
        assertEquals(RequestFill.SfvTrust.TRUSTED, RequestFill.sfvTrust(e, List.of(
                new RequestFill.DirFile("a.rar", 10, false, 1L, "carol"),
                new RequestFill.DirFile("a.nfo", 9, false, 0L, null)), "carol"));
        // the placeholder owner of remerged files does not make them the .sfv owner's
        assertEquals(RequestFill.SfvTrust.UNKNOWN_OWNER, RequestFill.sfvTrust(e, List.of(
                new RequestFill.DirFile("a.rar", 10, false, 1L, RequestFill.UNKNOWN_OWNER)),
                RequestFill.UNKNOWN_OWNER));
        // listed files with no owner: half of the listed bytes is not enough
        assertEquals(RequestFill.SfvTrust.NOT_UPLOADER, RequestFill.sfvTrust(e, List.of(
                new RequestFill.DirFile("a.rar", 10, false, 1L, "carol"),
                new RequestFill.DirFile("b.rar", 10, false, 2L, null)), "carol"));
    }

    // --- the owner of the .sfv file

    @Test
    public void sfvOwnerIsTheOwnerOfTheSfvFileTheZipscriptRead() {
        List<RequestFill.DirFile> files = List.of(
                new RequestFill.DirFile("a.rar", 10, false, 1L, "eve"),
                new RequestFill.DirFile("release.sfv", 50, false, 9L, "carol"));
        assertEquals("carol", ZipscriptSfvDir.owner(files, "release.sfv"));
        // the .sfv is gone, or the zipscript stored no name
        assertNull(ZipscriptSfvDir.owner(files, "other.sfv"));
        assertNull(ZipscriptSfvDir.owner(files, null));
        assertNull(ZipscriptSfvDir.owner(List.of(), "release.sfv"));
        // a stored owner of null stays unknown
        assertNull(ZipscriptSfvDir.owner(List.of(new RequestFill.DirFile("release.sfv", 50, false, 9L, null)),
                "release.sfv"));
    }

    @Test
    public void sfvOwnerIgnoresTheCaseOfTheStoredName() {
        List<RequestFill.DirFile> files = List.of(new RequestFill.DirFile("Release.SFV", 50, false, 9L, "carol"));
        assertEquals("carol", ZipscriptSfvDir.owner(files, "release.sfv"));
        // a file with exactly the stored name wins over one that differs only in case, whatever the order
        List<RequestFill.DirFile> both = List.of(
                new RequestFill.DirFile("RELEASE.sfv", 50, false, 9L, "eve"),
                new RequestFill.DirFile("release.sfv", 50, false, 9L, "carol"));
        assertEquals("carol", ZipscriptSfvDir.owner(both, "release.sfv"));
        assertEquals("eve", ZipscriptSfvDir.owner(both, "RELEASE.sfv"));
    }

    // --- the reply

    @Test
    public void oneReplyLinePerIgnoredSfvNamingItsDirectory() {
        Map<String, Object> env = new HashMap<>();
        env.put("request.owner", "bob");
        List<RequestFill.IgnoredSfv> ignored = List.of(
                new RequestFill.IgnoredSfv(DIR + "/CD1", RequestFill.SfvTrust.NOT_UPLOADER),
                new RequestFill.IgnoredSfv(DIR + "/CD2", RequestFill.SfvTrust.UNKNOWN_OWNER),
                new RequestFill.IgnoredSfv(DIR, RequestFill.SfvTrust.NOTHING_PRESENT));
        List<String> lines = Request.ignoredSfvLines(env, ignored,
                (key, lineEnv) -> key + " " + lineEnv.get("request.sfvdir") + " " + lineEnv.get("request.owner"));
        assertEquals(List.of(
                "reqfilled.sfvignored.notuploader " + DIR + "/CD1 bob",
                "reqfilled.sfvignored.unknownowner " + DIR + "/CD2 bob",
                "reqfilled.sfvignored.nothingpresent " + DIR + " bob"), lines);
        // the reply's own environment is left alone
        assertFalse(env.containsKey("request.sfvdir"));
        assertEquals(List.of(), Request.ignoredSfvLines(env, List.of(), (key, lineEnv) -> key));
    }

    @Test
    public void everyIgnoredReasonHasAReplyInBothThemes() throws IOException {
        for (String theme : List.of("ftp", "irc")) {
            String text = Files.readString(Path.of("src/main/resources/master/config/themes", theme,
                    "request.theme.default"), StandardCharsets.UTF_8);
            Set<String> keys = new HashSet<>();
            for (RequestFill.SfvTrust reason : RequestFill.SfvTrust.values()) {
                if (reason == RequestFill.SfvTrust.TRUSTED) {
                    continue;
                }
                String key = Request.ignoredSfvKey(reason);
                keys.add(key);
                assertTrue(text.contains("\n" + key + "="), theme + " " + key);
                String line = text.substring(text.indexOf("\n" + key + "=") + 1).lines().findFirst().orElseThrow();
                assertTrue(line.contains("${request.sfvdir}"), line);
            }
            assertEquals(3, keys.size());
        }
    }
}
