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
package org.drftpd.zipscript.master.sfv;

import org.drftpd.master.network.TransferState;
import org.drftpd.master.vfs.FileHandle;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StuckSfvUploadTest {

    private static long timeout(String value) {
        Properties cfg = new Properties();
        if (value != null) {
            cfg.setProperty(StuckSfvUpload.KEY, value);
        }
        return StuckSfvUpload.timeout(cfg);
    }

    @Test
    void timeoutFromTheConfig() {
        assertEquals(12000L, timeout(" 12 "));
        assertEquals(0L, timeout("0"));
        assertEquals(0L, timeout("-3"));
    }

    @Test
    void timeoutHasADefaultWhenItIsMissingOrNotANumber() {
        assertEquals(5000L, timeout(null));
        assertEquals(5000L, timeout(""));
        assertEquals(5000L, timeout("five"));
    }

    @Test
    void onlyAnUploadWithoutDataIsStuck() {
        assertTrue(StuckSfvUpload.isStuck(5000L, true, 0L, 5000L));
        assertFalse(StuckSfvUpload.isStuck(5000L, true, 0L, 4999L), "too early");
        assertFalse(StuckSfvUpload.isStuck(5000L, true, 1L, 60000L), "it got data");
        assertFalse(StuckSfvUpload.isStuck(5000L, false, 0L, 60000L), "not uploading");
    }

    @Test
    void neverStuckWhenTurnedOff() {
        assertFalse(StuckSfvUpload.isStuck(0L, true, 0L, 60000L));
    }

    private static TransferState transferOf(String path, boolean created) {
        TransferState state = new TransferState();
        state.setTransferFile(new FileHandle(path));
        state.setTransferFileCreated(created);
        return state;
    }

    @Test
    void uploadingIsTheTransferThatCreatedTheFile() {
        FileHandle sfv = new FileHandle("/rel/rel.sfv");
        assertTrue(StuckSfvUpload.isUploading(transferOf("/rel/rel.sfv", true), sfv));
        assertFalse(StuckSfvUpload.isUploading(transferOf("/rel/rel.sfv", false), sfv), "a download");
        assertFalse(StuckSfvUpload.isUploading(transferOf("/other/rel.sfv", true), sfv));
        assertFalse(StuckSfvUpload.isUploading(new TransferState(), sfv));
    }

    @Test
    void anotherTransferThatHoldsItsLockIsNotWaitedFor() throws Exception {
        TransferState other = transferOf("/other/file.r00", false);
        CompletableFuture<Void> locked = new CompletableFuture<>();
        CompletableFuture<Void> release = new CompletableFuture<>();
        // like receiveFile() and sendFile() while the slave does not answer
        Thread holder = new Thread(() -> {
            synchronized (other) {
                locked.complete(null);
                release.join();
            }
        });
        holder.setDaemon(true);
        holder.start();
        try {
            locked.get(10, TimeUnit.SECONDS);
            assertFalse(assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> StuckSfvUpload.isUploading(other, new FileHandle("/rel/rel.sfv"))));
        } finally {
            release.complete(null);
            holder.join(10000);
        }
    }

    @Test
    void sfvNameOfAnUpload() {
        assertEquals("rel.sfv", StuckSfvUpload.sfvName("STOR", "rel.sfv"));
        assertEquals("My Rel.SFV", StuckSfvUpload.sfvName("PRET", "STOR My Rel.SFV"));
        assertEquals("rel.sfv", StuckSfvUpload.sfvName("pret", "stor rel.sfv"));
    }

    @Test
    void noSfvNameForAnythingElse() {
        assertNull(StuckSfvUpload.sfvName("STOR", "rel.r00"));
        assertNull(StuckSfvUpload.sfvName("PRET", "RETR rel.sfv"));
        assertNull(StuckSfvUpload.sfvName("PRET", "LIST"));
        assertNull(StuckSfvUpload.sfvName("PRET", "STOR"));
        assertNull(StuckSfvUpload.sfvName("STOR", null));
        assertNull(StuckSfvUpload.sfvName("STOR", " "));
    }
}
