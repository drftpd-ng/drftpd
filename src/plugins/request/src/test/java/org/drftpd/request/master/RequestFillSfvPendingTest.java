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
 * An .sfv file that is not finished cannot be read, so SITE REQFILLED decides on it with the ownership rule of
 * a finished SFV, using the files that are there: it is ignored unless its owner uploaded most of them.
 * Goes through {@link RequestFill#ignorePendingSfv} like {@link ZipscriptSfvDir} does.
 */
public class RequestFillSfvPendingTest {

    private static final long MIN = RequestSettings.DEFAULT_FILL_MIN_SIZE;
    private static final String DIR = "/REQUESTS/REQUEST-by.bob-x";

    private static RequestFill.DirFile f(String name, String owner, long size) {
        return new RequestFill.DirFile(name, size, false, 1L, owner);
    }

    private static RequestFill.DirFile uploading(String name, String owner, long size) {
        return new RequestFill.DirFile(name, size, true, 0L, owner);
    }

    /**
     * a directory whose .sfv (owned by sfvOwner) is pending
     */
    private static RequestFill.Dir dir(String sfvOwner, List<RequestFill.DirFile> files) {
        return new RequestFill.Dir() {
            @Override
            public RequestFill.SfvCount sfv() throws RequestFill.SfvPendingException {
                return RequestFill.ignorePendingSfv(files, sfvOwner, DIR + "/a.sfv");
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

    private static RequestFill.Decision decide(String sfvOwner, boolean override, RequestFill.DirFile... files) {
        List<RequestFill.DirFile> list = new ArrayList<>(List.of(files));
        list.add(f("a.sfv", sfvOwner, 0));
        List<RequestFill.CountedFile> counted = new ArrayList<>();
        for (RequestFill.DirFile d : files) {
            counted.add(new RequestFill.CountedFile(DIR + "/" + d.name(), d.owner(), d.size()));
        }
        return RequestFill.decide(counted, () -> RequestFill.completeness(dir(sfvOwner, list)), MIN, override,
                n -> true);
    }

    @Test
    public void pendingSfvOfTheMainUploaderStillBlocks() {
        RequestFill.Decision d = decide("carol", false, f("r01.rar", "carol", MIN), f("r02.rar", "dave", MIN / 4));
        assertEquals(RequestFill.Status.SFV_PENDING, d.status());
        assertEquals(RequestFill.SfvState.PENDING, d.completeness().state());
        assertEquals(DIR, d.completeness().dir());
    }

    @Test
    public void pendingSfvOfTheMainUploaderIsStillForcedByOverride() {
        assertEquals(RequestFill.Status.ALLOWED,
                decide("carol", true, f("r01.rar", "carol", MIN)).status());
    }

    @Test
    public void pendingSfvOfSomeoneElseIsIgnored() {
        RequestFill.Decision d = decide("mallory", false, f("r01.rar", "carol", MIN), f("r02.rar", "carol", MIN));
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(RequestFill.SfvState.NO_SFV, d.completeness().state());
        assertEquals(List.of(new RequestFill.IgnoredSfv(DIR, RequestFill.SfvTrust.PENDING_NOT_UPLOADER)),
                d.completeness().ignored());
        assertEquals(List.of("carol"), d.credited());
        assertEquals(MIN * 2, d.total());
    }

    @Test
    public void ownerWithExactlyHalfIsNotTheMainUploader() {
        RequestFill.Decision d = decide("mallory", false, f("r01.rar", "mallory", MIN), f("r02.rar", "carol", MIN));
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(RequestFill.SfvTrust.PENDING_NOT_UPLOADER, d.completeness().ignored().get(0).reason());
    }

    @Test
    public void ownerWithMoreThanHalfBlocks() {
        assertEquals(RequestFill.Status.SFV_PENDING,
                decide("mallory", false, f("r01.rar", "mallory", MIN + 1), f("r02.rar", "carol", MIN)).status());
    }

    @Test
    public void pendingSfvWithAnUnknownOwnerIsIgnored() {
        for (String owner : new String[]{null, "", "  ", RequestFill.UNKNOWN_OWNER}) {
            RequestFill.Decision d = decide(owner, false, f("r01.rar", "carol", MIN));
            assertEquals(RequestFill.Status.ALLOWED, d.status(), String.valueOf(owner));
            assertEquals(RequestFill.SfvTrust.UNKNOWN_OWNER, d.completeness().ignored().get(0).reason());
        }
    }

    @Test
    public void pendingSfvAloneKeepsBlocking() {
        // nothing else is there yet, so nothing tells who the release is from
        for (String owner : new String[]{"mallory", null, RequestFill.UNKNOWN_OWNER}) {
            assertThrows(RequestFill.SfvPendingException.class,
                    () -> RequestFill.ignorePendingSfv(List.of(f("a.sfv", owner, 0)), owner, DIR + "/a.sfv"));
        }
        // empty and unfinished files, and other .sfv files, are not the release either
        assertThrows(RequestFill.SfvPendingException.class,
                () -> RequestFill.ignorePendingSfv(List.of(f("a.sfv", "mallory", 0), f("b.sfv", "carol", 99),
                        f("empty.rar", "carol", 0), uploading("r01.rar", "carol", MIN)), "mallory", DIR + "/a.sfv"));
    }

    @Test
    public void filesBeingUploadedDoNotCountForTheOwner() {
        // the owner's file is still uploading: only carol's finished file counts
        RequestFill.Decision d = decide("mallory", false, f("r01.rar", "carol", MIN),
                uploading("r02.rar", "mallory", MIN * 5));
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(1, d.completeness().ignored().size());
    }

    @Test
    public void filesWithoutOwnerCountInTheTotalNeverForTheSfvOwner() {
        assertEquals(RequestFill.Status.ALLOWED,
                decide("mallory", false, f("r01.rar", "mallory", MIN), f("r02.rar", null, MIN)).status());
    }

    /**
     * a directory with an unfinished a.sfv of firstOwner and an unfinished b.sfv of secondOwner, judged like
     * {@link ZipscriptSfvDir} does
     */
    private static RequestFill.Decision decideTwo(String firstOwner, String secondOwner,
                                                  RequestFill.DirFile... files) {
        List<RequestFill.DirFile> list = new ArrayList<>(List.of(files));
        list.add(f("a.sfv", firstOwner, 0));
        list.add(uploading("b.sfv", secondOwner, 0));
        List<RequestFill.PendingSfv> pending = List.of(new RequestFill.PendingSfv(DIR + "/a.sfv", firstOwner),
                new RequestFill.PendingSfv(DIR + "/b.sfv", secondOwner));
        RequestFill.Dir dir = new RequestFill.Dir() {
            @Override
            public RequestFill.SfvCount sfv() throws RequestFill.SfvPendingException {
                return RequestFill.ignorePendingSfvs(list, pending);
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
        List<RequestFill.CountedFile> counted = new ArrayList<>();
        for (RequestFill.DirFile d : files) {
            counted.add(new RequestFill.CountedFile(DIR + "/" + d.name(), d.owner(), d.size()));
        }
        return RequestFill.decide(counted, () -> RequestFill.completeness(dir), MIN, false, n -> true);
    }

    @Test
    public void mainUploadersPendingSfvBlocksWhenItComesSecond() {
        // mallory's unfinished .sfv comes first in the listing and is ignored; carol's, second, must still block
        RequestFill.Decision d = decideTwo("mallory", "carol", f("r01.rar", "carol", MIN),
                f("r02.rar", "carol", MIN));
        assertEquals(RequestFill.Status.SFV_PENDING, d.status());
        assertEquals(RequestFill.SfvState.PENDING, d.completeness().state());
    }

    @Test
    public void mainUploadersPendingSfvBlocksWhenItComesFirst() {
        assertEquals(RequestFill.Status.SFV_PENDING,
                decideTwo("carol", "mallory", f("r01.rar", "carol", MIN), f("r02.rar", "carol", MIN)).status());
    }

    @Test
    public void twoPendingSfvOfOthersAreIgnored() {
        RequestFill.Decision d = decideTwo("mallory", null, f("r01.rar", "carol", MIN), f("r02.rar", "carol", MIN));
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(RequestFill.SfvState.NO_SFV, d.completeness().state());
        // the directory is listed once, with the reason of the first ignored .sfv
        assertEquals(List.of(new RequestFill.IgnoredSfv(DIR, RequestFill.SfvTrust.PENDING_NOT_UPLOADER)),
                d.completeness().ignored());
        assertEquals(List.of("carol"), d.credited());
    }

    @Test
    public void everyPendingSfvIsJudged() throws Exception {
        List<RequestFill.DirFile> files = List.of(f("r01.rar", "carol", MIN));
        // one blocking .sfv among ignored ones blocks, wherever it is
        for (int i = 0; i < 3; i++) {
            List<RequestFill.PendingSfv> pending = new ArrayList<>();
            for (int j = 0; j < 3; j++) {
                pending.add(new RequestFill.PendingSfv(DIR + "/" + j + ".sfv", i == j ? "carol" : "mallory"));
            }
            assertThrows(RequestFill.SfvPendingException.class, () -> RequestFill.ignorePendingSfvs(files, pending),
                    "blocking .sfv at " + i);
        }
        RequestFill.SfvCount c = RequestFill.ignorePendingSfvs(files, List.of(
                new RequestFill.PendingSfv(DIR + "/0.sfv", null),
                new RequestFill.PendingSfv(DIR + "/1.sfv", "mallory")));
        assertEquals(RequestFill.SfvTrust.UNKNOWN_OWNER, c.trust());
        assertEquals(0, c.total());
    }

    @Test
    public void anIgnoredPendingSfvListsNothing() throws Exception {
        RequestFill.SfvCount c = RequestFill.ignorePendingSfv(List.of(f("r01.rar", "carol", MIN)), "mallory", "x");
        assertEquals(0, c.total());
        assertEquals(RequestFill.SfvTrust.PENDING_NOT_UPLOADER, c.trust());
    }
}
