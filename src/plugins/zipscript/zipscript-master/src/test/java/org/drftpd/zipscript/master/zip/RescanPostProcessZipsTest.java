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
package org.drftpd.zipscript.master.zip;

import org.drftpd.zipscript.master.zip.RescanPostProcessZips.DizAction;
import org.drftpd.zipscript.master.zip.vfs.ZipscriptVFSDataZip.DizReadResult.Status;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RescanPostProcessZipsTest {

    @Test
    void zipExtensionIsCaseInsensitive() {
        assertTrue(RescanPostProcessZips.isZip("a.zip"));
        assertTrue(RescanPostProcessZips.isZip("a.ZIP"));
        assertTrue(RescanPostProcessZips.isZip("a.Zip"));
        assertFalse(RescanPostProcessZips.isZip("a.zip.nfo"));
        assertFalse(RescanPostProcessZips.isZip("a.rar"));
    }

    @Test
    void foundDizIsSet() {
        assertEquals(DizAction.SET, RescanPostProcessZips.decideResult(Status.FOUND));
    }

    @Test
    void missingDizIsDroppedNotRestored() {
        assertEquals(DizAction.DROP, RescanPostProcessZips.decideResult(Status.NOT_FOUND));
    }

    @Test
    void unavailableSlavesKeepPreviousDiz() {
        assertEquals(DizAction.KEEP, RescanPostProcessZips.decideResult(Status.UNAVAILABLE));
    }
}
