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

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SITE REQFILLED with reqfilled.credit=uploaders (and =runner, the 4.0.12 behaviour).
 */
public class RequestFillCreditTest {

    private static final long MIN = RequestSettings.DEFAULT_FILL_MIN_SIZE;
    private static final Predicate<String> ALL_USERS = name -> true;

    private static FileHandle file(String name, String owner, long size, boolean uploading) {
        return new FileHandle("/REQUESTS/x/" + name) {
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

    private static List<Map.Entry<String, Long>> files(FileHandle... handles) {
        return Request.countedFiles(List.of(handles));
    }

    /**
     * A directory with an SFV of total files, present of them there, or no SFV if total is negative.
     */
    private static RequestFill.Dir dir(String path, int present, int total, RequestFill.Dir... children) {
        return new RequestFill.Dir() {
            @Override
            public RequestFill.SfvCount sfv() {
                return total < 0 ? null : new RequestFill.SfvCount(present, total);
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

    // --- who gets the credit

    @Test
    public void oneUploaderIsCreditedNotTheRunner() {
        List<Map.Entry<String, Long>> f = files(file("a.rar", "alice", MIN, false), file("b.rar", "alice", MIN, false));
        assertEquals(List.of("alice"), RequestFill.credited(RequestFill.CreditMode.UPLOADERS, "bob", f, ALL_USERS));
    }

    @Test
    public void everyUploaderGetsOneCredit() {
        List<Map.Entry<String, Long>> f = files(file("a.rar", "alice", MIN, false), file("b.rar", "carol", 10, false),
                file("c.rar", "alice", MIN, false), file("cd2/d.rar", "dave", 1, false));
        assertEquals(List.of("alice", "carol", "dave"),
                RequestFill.credited(RequestFill.CreditMode.UPLOADERS, "alice", f, ALL_USERS));
    }

    @Test
    public void runnerWhoUploadedNothingGetsNothing() {
        List<Map.Entry<String, Long>> f = files(file("a.rar", "alice", MIN, false));
        assertFalse(RequestFill.credited(RequestFill.CreditMode.UPLOADERS, "siteop", f, ALL_USERS).contains("siteop"));
    }

    @Test
    public void emptyAndUploadingFilesGiveNoCredit() {
        List<Map.Entry<String, Long>> f = files(file("a.rar", "alice", MIN, false), file("b.nfo", "bob", 0, false),
                file("c.rar", "carol", MIN, true));
        assertEquals(List.of("alice"), RequestFill.credited(RequestFill.CreditMode.UPLOADERS, "bob", f, ALL_USERS));
    }

    @Test
    public void deletedUsersAreSkipped() {
        List<Map.Entry<String, Long>> f = files(file("a.rar", "alice", MIN, false), file("b.rar", "gone", MIN, false),
                file("c.rar", "nobody", MIN, false));
        assertEquals(List.of("alice"),
                RequestFill.credited(RequestFill.CreditMode.UPLOADERS, "bob", f, name -> name.equals("alice")));
        assertEquals(List.of(), RequestFill.credited(RequestFill.CreditMode.UPLOADERS, "bob", f, name -> false));
    }

    @Test
    public void runnerModeCreditsTheRunnerAsIn4012() {
        List<Map.Entry<String, Long>> f = files(file("a.rar", "alice", MIN, false), file("b.rar", "bob", MIN, false));
        assertEquals(List.of("alice"), RequestFill.credited(RequestFill.CreditMode.RUNNER, "alice", f, ALL_USERS));
        // the 4.0.12 checks still decide who may run it in that mode
        assertEquals(Request.FillCheck.ALLOWED, Request.checkFill("alice", false, f, MIN));
        assertEquals(Request.FillCheck.NOT_UPLOADER, Request.checkFill("carol", false, f, MIN));
        assertEquals(Request.FillCheck.ALLOWED, Request.checkFill("siteop", true, f, MIN));
        assertEquals(Request.FillCheck.TOO_SMALL,
                Request.checkFill("dave", false, files(file("a.rar", "dave", MIN - 1, false)), MIN));
    }

    // --- whether the fill counts

    @Test
    public void ownersTogetherMustReachTheMinimum() {
        List<Map.Entry<String, Long>> f = files(file("a.rar", "alice", MIN / 2, false), file("b.rar", "bob", MIN / 2, false));
        assertEquals(RequestFill.Status.ALLOWED, RequestFill.check(f, () -> RequestFill.Completeness.NO_SFV, MIN));
        f = files(file("a.rar", "alice", MIN / 2, false), file("b.rar", "bob", MIN / 2 - 1, false));
        assertEquals(RequestFill.Status.TOO_SMALL, RequestFill.check(f, () -> RequestFill.Completeness.NO_SFV, MIN));
    }

    @Test
    public void noFilesIsEmptyAndTheSfvIsNotRead() {
        AtomicBoolean asked = new AtomicBoolean();
        List<Map.Entry<String, Long>> f = files(file("a.nfo", "alice", 0, false), file("b.rar", "alice", MIN, true));
        assertEquals(RequestFill.Status.EMPTY, RequestFill.check(f, () -> {
            asked.set(true);
            return RequestFill.Completeness.COMPLETE;
        }, MIN));
        assertFalse(asked.get());
        assertEquals(RequestFill.Status.EMPTY, RequestFill.check(List.of(), () -> RequestFill.Completeness.NO_SFV, MIN));
    }

    @Test
    public void completeSfvCounts() {
        RequestFill.Completeness c = RequestFill.completeness(dir("/REQUESTS/x", 3, 3, dir("/REQUESTS/x/Sample", 0, -1)));
        assertEquals(RequestFill.SfvState.COMPLETE, c.state());
        List<Map.Entry<String, Long>> f = files(file("a.rar", "alice", MIN, false));
        assertEquals(RequestFill.Status.ALLOWED, RequestFill.check(f, () -> c, MIN));
    }

    @Test
    public void incompleteSfvIsRefusedWithDirAndCount() {
        RequestFill.Completeness c = RequestFill.completeness(dir("/REQUESTS/x", -1, -1,
                dir("/REQUESTS/x/CD1", 10, 10), dir("/REQUESTS/x/CD2", 7, 10)));
        assertEquals(new RequestFill.Completeness(RequestFill.SfvState.INCOMPLETE, "/REQUESTS/x/CD2", 7, 10), c);
        List<Map.Entry<String, Long>> f = files(file("a.rar", "alice", MIN * 100, false));
        assertEquals(RequestFill.Status.INCOMPLETE, RequestFill.check(f, () -> c, MIN));
    }

    @Test
    public void completeSfvStillNeedsTheMinimum() {
        List<Map.Entry<String, Long>> f = files(file("a.rar", "alice", 10, false));
        assertEquals(RequestFill.Status.TOO_SMALL, RequestFill.check(f, () -> RequestFill.Completeness.COMPLETE, MIN));
    }

    @Test
    public void noSfvUsesTheSizeFallback() {
        assertEquals(RequestFill.Completeness.NO_SFV,
                RequestFill.completeness(dir("/REQUESTS/x", -1, -1, dir("/REQUESTS/x/Sample", -1, -1))));
        assertEquals(RequestFill.Status.ALLOWED,
                RequestFill.check(files(file("a.pdf", "alice", MIN, false)), () -> RequestFill.Completeness.NO_SFV, MIN));
        assertEquals(RequestFill.Status.TOO_SMALL,
                RequestFill.check(files(file("a.pdf", "alice", MIN - 1, false)), () -> RequestFill.Completeness.NO_SFV, MIN));
    }

    @Test
    public void unreadableSfvIsRefused() {
        RequestFill.Dir broken = new RequestFill.Dir() {
            @Override
            public RequestFill.SfvCount sfv() throws IOException {
                throw new IOException("slave offline");
            }

            @Override
            public Collection<RequestFill.Dir> children() {
                return List.of();
            }

            @Override
            public String path() {
                return "/REQUESTS/x/CD1";
            }
        };
        RequestFill.Completeness c = RequestFill.completeness(dir("/REQUESTS/x", -1, -1, broken));
        assertEquals(RequestFill.SfvState.ERROR, c.state());
        assertEquals("/REQUESTS/x/CD1", c.dir());
        assertEquals(RequestFill.Status.SFV_ERROR,
                RequestFill.check(files(file("a.rar", "alice", MIN, false)), () -> c, MIN));
    }

    @Test
    public void missingZipscriptUsesTheSizeFallback() {
        RequestFill.Completeness c = RequestFill.completenessOrUnknown(() -> {
            throw new NoClassDefFoundError("org/drftpd/zipscript/master/sfv/vfs/ZipscriptVFSDataSFV");
        });
        assertEquals(RequestFill.Completeness.UNKNOWN, c);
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
                return "/REQUESTS/x";
            }
        };
        assertEquals(RequestFill.Completeness.UNKNOWN, RequestFill.completenessOrUnknown(() -> needsZipscript));
        assertEquals(RequestFill.Status.ALLOWED,
                RequestFill.check(files(file("a.rar", "alice", MIN, false)), () -> c, MIN));
        assertEquals(RequestFill.Status.TOO_SMALL,
                RequestFill.check(files(file("a.rar", "alice", MIN - 1, false)), () -> c, MIN));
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
}
