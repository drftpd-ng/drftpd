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
package org.drftpd.zipscript.master.zip.vfs;

import org.drftpd.zipscript.common.zip.DizInfo;
import org.drftpd.zipscript.master.zip.vfs.ZipscriptVFSDataZip.DizReadResult.Status;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZipscriptVFSDataZipTest {

    private static DizInfo diz(boolean valid) {
        DizInfo info = new DizInfo();
        info.setValid(valid);
        return info;
    }

    @Test
    void completeZipIsEligibleCaseInsensitive() {
        assertTrue(ZipscriptVFSDataZip.isEligibleZip("a.zip", true, false, 10, 5));
        assertTrue(ZipscriptVFSDataZip.isEligibleZip("a.ZIP", true, false, 10, 5));
    }

    @Test
    void uploadingZipIsNotEligible() {
        assertFalse(ZipscriptVFSDataZip.isEligibleZip("a.zip", true, true, 10, 5));
    }

    @Test
    void unfinishedTransferZipIsNotEligible() {
        assertFalse(ZipscriptVFSDataZip.isEligibleZip("a.zip", true, false, 10, -1));
    }

    @Test
    void emptyNonFileOrNonZipIsNotEligible() {
        assertFalse(ZipscriptVFSDataZip.isEligibleZip("a.zip", true, false, 0, 5));
        assertFalse(ZipscriptVFSDataZip.isEligibleZip("a.zip", false, false, 10, 5));
        assertFalse(ZipscriptVFSDataZip.isEligibleZip("a.rar", true, false, 10, 5));
        assertFalse(ZipscriptVFSDataZip.isEligibleZip("a.zip.nfo", true, false, 10, 5));
    }

    @Test
    void validDizIsFound() {
        assertEquals(Status.FOUND, ZipscriptVFSDataZip.decideStatus(true, diz(true)));
    }

    @Test
    void readButInvalidDizIsNotFound() {
        assertEquals(Status.NOT_FOUND, ZipscriptVFSDataZip.decideStatus(true, diz(false)));
        assertEquals(Status.NOT_FOUND, ZipscriptVFSDataZip.decideStatus(true, null));
    }

    @Test
    void nothingReadIsUnavailable() {
        // all eligible zips unreadable, or no eligible zip at all (e.g. only uploading ones)
        assertEquals(Status.UNAVAILABLE, ZipscriptVFSDataZip.decideStatus(false, null));
    }
}
