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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.drftpd.master.vfs.FileHandle;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SITE REQFILLED with reqfilled.credit=uploaders (and =runner, the 4.0.12 behaviour).
 */
public class RequestFillCreditTest {

    private static final long MIN = RequestSettings.DEFAULT_FILL_MIN_SIZE;
    private static final String DIR = "/REQUESTS/REQUEST-by.bob-x";
    private static final Predicate<String> ALL_USERS = name -> true;
    private static final Supplier<RequestFill.Completeness> NO_SFV = () -> RequestFill.Completeness.NO_SFV;

    private static RequestFill.CountedFile f(String name, String owner, long size) {
        return new RequestFill.CountedFile(DIR + "/" + name, owner, size);
    }

    private static RequestFill.Decision decide(Supplier<RequestFill.Completeness> sfv, boolean override,
                                               Predicate<String> isUser, RequestFill.CountedFile... files) {
        return RequestFill.decide(List.of(files), sfv, MIN, override, isUser);
    }

    private static RequestFill.Decision decide(Supplier<RequestFill.Completeness> sfv, RequestFill.CountedFile... files) {
        return decide(sfv, false, ALL_USERS, files);
    }

    /**
     * A directory whose SFV lists the given files (all present), or with no SFV if sfv is null.
     */
    private static RequestFill.Dir dir(String path, RequestFill.SfvCount sfv, RequestFill.Dir... children) {
        return new RequestFill.Dir() {
            @Override
            public RequestFill.SfvCount sfv() {
                return sfv;
            }

            @Override
            public Collection<RequestFill.Dir> children() {
                return List.of(children);
            }

            @Override
            public String path() {
                return path;
            }
        };
    }

    private static RequestFill.Dir failing(String path, Exception e) {
        return new RequestFill.Dir() {
            @Override
            public RequestFill.SfvCount sfv() throws Exception {
                throw e;
            }

            @Override
            public Collection<RequestFill.Dir> children() {
                return List.of();
            }

            @Override
            public String path() {
                return path;
            }
        };
    }

    private static RequestFill.SfvCount sfv(int total, String... present) {
        return new RequestFill.SfvCount(present.length, total, Set.of(present));
    }

    // --- who gets the credit

    @Test
    public void oneUploaderIsCreditedNotTheRunner() {
        RequestFill.Decision d = decide(NO_SFV, f("a.rar", "alice", MIN), f("b.rar", "alice", MIN));
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(List.of("alice"), d.credited());
    }

    @Test
    public void everyUploaderOfAtLeastMinsizeGetsOneCredit() {
        RequestFill.Decision d = decide(NO_SFV, f("a.rar", "alice", MIN / 2), f("b.rar", "carol", MIN),
                f("c.rar", "alice", MIN / 2), f("cd2/d.rar", "dave", MIN * 3));
        assertEquals(List.of("alice", "carol", "dave"), d.credited());
    }

    @Test
    public void oneByteFileEarnsNothing() {
        // dropping a tiny file into someone else's release is no longer worth a fill
        RequestFill.Decision d = decide(NO_SFV, f("a.rar", "alice", MIN), f("x.txt", "mallory", 1),
                f("Sample/s.mkv", "eve", MIN - 1));
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(List.of("alice"), d.credited());
    }

    @Test
    public void nobodyQualifyingIsRefused() {
        RequestFill.Decision d = decide(NO_SFV, f("a.rar", "alice", MIN / 2), f("b.rar", "bob", MIN / 2));
        assertEquals(RequestFill.Status.NO_UPLOADER, d.status());
        assertEquals(List.of(), d.credited());
    }

    @Test
    public void deletedUsersAreSkipped() {
        Predicate<String> onlyAlice = "alice"::equals;
        RequestFill.Decision d = decide(NO_SFV, false, onlyAlice,
                f("a.rar", "alice", MIN), f("b.rar", "gone", MIN), f("c.rar", "nobody", MIN));
        assertEquals(List.of("alice"), d.credited());
        d = decide(NO_SFV, false, onlyAlice, f("b.rar", "gone", MIN));
        assertEquals(RequestFill.Status.NO_UPLOADER, d.status());
    }

    @Test
    public void runnerWhoUploadedNothingGetsNothing() {
        RequestFill.Decision d = decide(NO_SFV, true, ALL_USERS, f("a.rar", "alice", MIN));
        assertEquals(List.of("alice"), d.credited());
    }

    @Test
    public void emptyAndUploadingFilesDoNotCount() {
        List<RequestFill.CountedFile> files = Request.countedFileList(List.of(
                handle("a.rar", "alice", MIN, false), handle("b.nfo", "bob", 0, false),
                handle("c.rar", "carol", MIN * 5, true)));
        assertEquals(List.of(new RequestFill.CountedFile(DIR + "/a.rar", "alice", MIN),
                new RequestFill.CountedFile(DIR + "/b.nfo", "bob", 0)), files);
        RequestFill.Decision d = RequestFill.decide(files, NO_SFV, MIN, false, ALL_USERS);
        assertEquals(List.of("alice"), d.credited());
        assertEquals(MIN, d.total());
    }

    @Test
    public void overrideFillsWithoutQualifyingUploaderAndCreditsNobody() {
        RequestFill.Decision d = decide(NO_SFV, true, ALL_USERS, f("a.rar", "alice", MIN / 2), f("b.rar", "bob", MIN / 2));
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(List.of(), d.credited());
        // the total still has to reach the minimum
        d = decide(NO_SFV, true, ALL_USERS, f("a.rar", "alice", MIN - 1));
        assertEquals(RequestFill.Status.TOO_SMALL, d.status());
    }

    // --- whether the fill counts

    @Test
    public void ownersTogetherMustReachTheMinimum() {
        assertEquals(RequestFill.Status.TOO_SMALL,
                decide(NO_SFV, f("a.rar", "alice", MIN / 2), f("b.rar", "bob", MIN / 2 - 1)).status());
    }

    @Test
    public void noFilesIsEmptyAndTheSfvIsNotRead() {
        AtomicBoolean asked = new AtomicBoolean();
        Supplier<RequestFill.Completeness> sfv = () -> {
            asked.set(true);
            return RequestFill.Completeness.NO_SFV;
        };
        assertEquals(RequestFill.Status.EMPTY, decide(sfv, f("a.nfo", "alice", 0)).status());
        assertEquals(RequestFill.Status.EMPTY, decide(sfv).status());
        assertFalse(asked.get());
    }

    @Test
    public void completeSfvCountsOnlyListedFiles() {
        RequestFill.Completeness c = RequestFill.completeness(dir(DIR, sfv(2, "a.rar", "a.r00"),
                dir(DIR + "/Sample", null)));
        assertEquals(RequestFill.SfvState.COMPLETE, c.state());
        assertTrue(c.sfvOnly());
        assertEquals(Set.of(DIR + "/a.rar", DIR + "/a.r00"), c.verified());
        RequestFill.Decision d = decide(() -> c, f("a.rar", "alice", MIN), f("a.r00", "carol", MIN / 2),
                f("a.sfv", "alice", 100), f("Sample/s.mkv", "mallory", MIN * 50), f("x.txt", "eve", MIN * 2));
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(List.of("alice"), d.credited());
        assertEquals(MIN + MIN / 2, d.total());
    }

    @Test
    public void filesOutsideTheSfvDoNotReachTheMinimum() {
        RequestFill.Completeness c = RequestFill.completeness(dir(DIR, sfv(1, "a.rar")));
        assertEquals(RequestFill.Status.TOO_SMALL,
                decide(() -> c, f("a.rar", "alice", 10), f("big.mkv", "alice", MIN * 10)).status());
    }

    @Test
    public void incompleteSfvIsRefusedWithDirAndCount() {
        RequestFill.Completeness c = RequestFill.completeness(dir(DIR, null,
                dir(DIR + "/CD1", sfv(2, "a.rar", "a.r00")), dir(DIR + "/CD2", sfv(10, "b.rar"))));
        assertEquals(RequestFill.SfvState.INCOMPLETE, c.state());
        assertEquals(DIR + "/CD2", c.dir());
        assertEquals(1, c.present());
        assertEquals(10, c.total());
        RequestFill.Decision d = decide(() -> c, f("CD1/a.rar", "alice", MIN * 100));
        assertEquals(RequestFill.Status.INCOMPLETE, d.status());
        // the override forces it, only the listed files count
        d = decide(() -> c, true, ALL_USERS, f("CD1/a.rar", "alice", MIN), f("CD2/b.rar", "bob", MIN),
                f("CD2/junk.bin", "mallory", MIN));
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(List.of("alice", "bob"), d.credited());
    }

    @Test
    public void sfvStillUploadingIsRefusedNotNoSfv() {
        RequestFill.Completeness c = RequestFill.completeness(dir(DIR, null,
                failing(DIR + "/CD1", new RequestFill.SfvPendingException(DIR + "/CD1/a.sfv"))));
        assertEquals(RequestFill.SfvState.PENDING, c.state());
        assertEquals(DIR + "/CD1", c.dir());
        assertFalse(c.sfvOnly());
        assertEquals(RequestFill.Status.SFV_PENDING, decide(() -> c, f("CD1/a.rar", "alice", MIN)).status());
        // the override skips it, all the files count then
        assertEquals(List.of("alice"), decide(() -> c, true, ALL_USERS, f("CD1/a.rar", "alice", MIN)).credited());
    }

    @Test
    public void unreadableSfvIsRefused() {
        RequestFill.Completeness c = RequestFill.completeness(dir(DIR, null,
                failing(DIR + "/CD1", new IOException("slave offline"))));
        assertEquals(RequestFill.SfvState.ERROR, c.state());
        assertEquals(DIR + "/CD1", c.dir());
        assertEquals(RequestFill.Status.SFV_ERROR, decide(() -> c, f("CD1/a.rar", "alice", MIN)).status());
        assertEquals(RequestFill.Status.ALLOWED, decide(() -> c, true, ALL_USERS, f("CD1/a.rar", "alice", MIN)).status());
    }

    @Test
    public void zipscriptFailureUsesTheSizeRules() {
        IllegalStateException boom = new IllegalStateException("issuer not registered");
        RequestFill.Completeness c = RequestFill.completeness(dir(DIR, null, failing(DIR + "/CD1", boom)));
        assertEquals(RequestFill.SfvState.UNKNOWN, c.state());
        assertSame(boom, c.cause());
        assertEquals(RequestFill.Status.ALLOWED, decide(() -> c, f("CD1/a.rar", "alice", MIN)).status());
        assertEquals(RequestFill.Status.TOO_SMALL, decide(() -> c, f("CD1/a.rar", "alice", MIN - 1)).status());
    }

    @Test
    public void noSfvUsesTheSizeRules() {
        assertEquals(RequestFill.Completeness.NO_SFV,
                RequestFill.completeness(dir(DIR, null, dir(DIR + "/Sample", null))));
        assertEquals(RequestFill.Status.ALLOWED, decide(NO_SFV, f("a.pdf", "alice", MIN)).status());
        assertEquals(RequestFill.Status.TOO_SMALL, decide(NO_SFV, f("a.pdf", "alice", MIN - 1)).status());
    }

    @Test
    public void missingZipscriptUsesTheSizeRules() {
        RequestFill.Completeness c = RequestFill.completenessOrUnknown(() -> {
            throw new NoClassDefFoundError("org/drftpd/zipscript/master/sfv/vfs/ZipscriptVFSDataSFV");
        });
        assertEquals(RequestFill.SfvState.UNKNOWN, c.state());
        assertInstanceOf(LinkageError.class, c.cause());
        RequestFill.Dir needsZipscript = new RequestFill.Dir() {
            @Override
            public RequestFill.SfvCount sfv() {
                throw new NoClassDefFoundError("org/drftpd/zipscript/common/sfv/SFVInfo");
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
        assertEquals(RequestFill.SfvState.UNKNOWN, RequestFill.completenessOrUnknown(() -> needsZipscript).state());
        assertEquals(RequestFill.Status.ALLOWED, decide(() -> c, f("a.rar", "alice", MIN)).status());
        assertEquals(RequestFill.Status.TOO_SMALL, decide(() -> c, f("a.rar", "alice", MIN - 1)).status());
    }

    // --- SFV entries against the files of the directory

    @Test
    public void sfvEntriesNeedAFinishedNonEmptyFileWithTheRightCrc() {
        Map<String, Long> entries = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        entries.put("a.rar", 0x1111L);
        entries.put("a.r00", 0x2222L);
        entries.put("a.r01", 0x3333L);
        entries.put("a.r02", 0x4444L);
        entries.put("a.r03", 0x5555L);
        entries.put("a.r04", 0x6666L);
        entries.put("a.r05", 0x7777L);
        RequestFill.SfvCount count = RequestFill.countSfv(entries, List.of(
                new RequestFill.DirFile("A.RAR", 10, false, 0x1111L),   // present, name case does not matter
                new RequestFill.DirFile("a.r00", 10, false, 0x9999L),   // wrong CRC
                new RequestFill.DirFile("a.r01", 10, false, 0L),        // CRC not known yet
                new RequestFill.DirFile("a.r02", 10, true, 0x4444L),    // still uploading
                new RequestFill.DirFile("a.r03", 0, false, 0x5555L),    // empty
                new RequestFill.DirFile("a.r04", 10, false, 0x6666L),   // present
                new RequestFill.DirFile("x.nfo", 10, false, 0x1234L))); // not in the SFV; a.r05 is missing
        assertEquals(2, count.present());
        assertEquals(7, count.total());
        assertEquals(Set.of("A.RAR", "a.r04"), count.verified());
        assertFalse(count.complete());
    }

    @Test
    public void sfvWithAllEntriesIsComplete() {
        Map<String, Long> entries = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        entries.put("a.rar", 0x1111L);
        RequestFill.SfvCount count = RequestFill.countSfv(entries,
                List.of(new RequestFill.DirFile("a.rar", 10, false, 0x1111L)));
        assertTrue(count.complete());
    }

    // --- reqfilled.credit=runner, the 4.0.12 behaviour

    @Test
    public void runnerModeKeepsThe4012Checks() {
        List<Map.Entry<String, Long>> f = List.of(Map.entry("alice", MIN), Map.entry("bob", MIN));
        assertEquals(Request.FillCheck.ALLOWED, Request.checkFill("alice", false, f, MIN));
        assertEquals(Request.FillCheck.NOT_UPLOADER, Request.checkFill("carol", false, f, MIN));
        assertEquals(Request.FillCheck.ALLOWED, Request.checkFill("siteop", true, f, MIN));
        assertEquals(Request.FillCheck.TOO_SMALL, Request.checkFill("dave", false, List.of(Map.entry("dave", MIN - 1)), MIN));
    }

    // --- reqfilled.credit

    @Test
    public void creditDefaultsToUploaders() {
        assertEquals(RequestFill.CreditMode.UPLOADERS, new RequestSettings(new Properties()).getRequestFillCredit());
        assertEquals(RequestFill.CreditMode.UPLOADERS, RequestSettings.parseFillCredit(null));
        assertEquals(RequestFill.CreditMode.UPLOADERS, RequestSettings.parseFillCredit("  "));
    }

    @Test
    public void creditValuesAreRead() {
        assertEquals(RequestFill.CreditMode.UPLOADERS, RequestSettings.parseFillCredit("uploaders"));
        assertEquals(RequestFill.CreditMode.RUNNER, RequestSettings.parseFillCredit("runner"));
        assertEquals(RequestFill.CreditMode.RUNNER, RequestSettings.parseFillCredit(" Runner "));
        Properties p = new Properties();
        p.setProperty(RequestSettings.FILL_CREDIT_KEY, "runner");
        assertEquals(RequestFill.CreditMode.RUNNER, new RequestSettings(p).getRequestFillCredit());
    }

    @Test
    public void invalidCreditWarnsAndUsesUploaders() {
        List<String> warnings = new ArrayList<>();
        Logger logger = (Logger) LogManager.getLogger(RequestSettings.class);
        AbstractAppender appender = new AbstractAppender("RequestFillCreditTest", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                warnings.add(event.getLevel() + " " + event.getMessage().getFormattedMessage());
            }
        };
        appender.start();
        logger.addAppender(appender);
        try {
            for (String value : List.of("everyone", "runners", "uploader", "1")) {
                warnings.clear();
                assertEquals(RequestFill.CreditMode.UPLOADERS, RequestSettings.parseFillCredit(value), value);
                assertEquals(1, warnings.stream().filter(w -> w.startsWith("WARN") && w.contains("reqfilled.credit")
                        && w.contains(value)).count(), value);
            }
            Properties p = new Properties();
            p.setProperty(RequestSettings.FILL_CREDIT_KEY, "nobody");
            warnings.clear();
            RequestSettings settings = new RequestSettings(p);
            settings.reload(p);
            assertEquals(RequestFill.CreditMode.UPLOADERS, settings.getRequestFillCredit());
            assertEquals(1, warnings.stream().filter(w -> w.startsWith("WARN") && w.contains("reqfilled.credit")).count());
        } finally {
            logger.removeAppender(appender);
            appender.stop();
        }
    }

    private static FileHandle handle(String name, String owner, long size, boolean uploading) {
        return new FileHandle(DIR + "/" + name) {
            @Override
            public String getUsername() {
                return owner;
            }

            @Override
            public long getSize() {
                return size;
            }

            @Override
            public boolean isUploading() {
                return uploading;
            }
        };
    }
}
