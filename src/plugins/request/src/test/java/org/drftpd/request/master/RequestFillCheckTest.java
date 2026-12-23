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

import java.util.AbstractMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class RequestFillCheckTest {

    @Test
    public void uploaderCanFill() {
        assertEquals(Request.FillCheck.ALLOWED, Request.checkFiller("alice", false, List.of("alice")));
        assertEquals(Request.FillCheck.ALLOWED, Request.checkFiller("alice", false, List.of("bob", "alice")));
    }

    @Test
    public void otherUsersFilesOnlyIsRefused() {
        assertEquals(Request.FillCheck.NOT_UPLOADER, Request.checkFiller("alice", false, List.of("bob")));
        assertEquals(Request.FillCheck.NOT_UPLOADER, Request.checkFiller("alice", false, List.of("bob", "carol")));
    }

    @Test
    public void nobodyOwnedFilesAreRefused() {
        assertEquals(Request.FillCheck.NOT_UPLOADER, Request.checkFiller("alice", false, List.of("nobody")));
    }

    @Test
    public void overrideCanFillNonEmpty() {
        assertEquals(Request.FillCheck.ALLOWED, Request.checkFiller("siteop", true, List.of("bob")));
    }

    @Test
    public void emptyDirIsRefusedEvenForOverride() {
        assertEquals(Request.FillCheck.EMPTY, Request.checkFiller("alice", false, List.of()));
        assertEquals(Request.FillCheck.EMPTY, Request.checkFiller("siteop", true, List.of()));
    }

    @Test
    public void zeroByteFilesDoNotCount() {
        List<Map.Entry<String, Long>> files = List.of(Map.entry("alice", 0L));
        assertEquals(Request.FillCheck.EMPTY, Request.checkFiller("alice", false, Request.nonEmptyFileOwners(files)));
        assertEquals(Request.FillCheck.EMPTY, Request.checkFiller("siteop", true, Request.nonEmptyFileOwners(files)));

        files = List.of(Map.entry("alice", 0L), Map.entry("bob", 10L));
        assertEquals(Request.FillCheck.NOT_UPLOADER, Request.checkFiller("alice", false, Request.nonEmptyFileOwners(files)));
        assertEquals(Request.FillCheck.ALLOWED, Request.checkFiller("bob", false, Request.nonEmptyFileOwners(files)));
    }

    @Test
    public void filesWithoutOwnerAreSkipped() {
        List<Map.Entry<String, Long>> files = List.of(
                new AbstractMap.SimpleEntry<>(null, 10L), new AbstractMap.SimpleEntry<>("alice", 10L));
        assertEquals(List.of("alice"), Request.nonEmptyFileOwners(files));
        assertEquals(Request.FillCheck.NOT_UPLOADER, Request.checkFiller("bob", false, Request.nonEmptyFileOwners(files)));
    }
}
