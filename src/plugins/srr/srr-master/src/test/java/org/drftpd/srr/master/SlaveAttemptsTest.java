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
package org.drftpd.srr.master;

import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.master.exceptions.SlaveResponseTimeoutException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.exceptions.UnsupportedSlaveCommandException;
import org.drftpd.srr.common.RarFormatException;
import org.junit.jupiter.api.Test;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

public class SlaveAttemptsTest {

    private final List<String> asked = new ArrayList<>();

    private AsyncResponse run(List<String> slaves, SlaveAttempts.Attempt<String> attempt) throws IOException {
        return SlaveAttempts.firstAnswer("/MOVIES/rel/rel.rar", slaves, Function.identity(), s -> {
            asked.add(s);
            return attempt.run(s);
        });
    }

    private static RemoteIOException timeout() {
        return new RemoteIOException(new SlaveResponseTimeoutException("too slow"));
    }

    @Test
    public void timeoutTriesTheNextSlave() throws IOException {
        AsyncResponse ok = new AsyncResponse("1");
        AsyncResponse r = run(List.of("slow", "fast"), s -> {
            if (s.equals("slow")) {
                throw timeout();
            }
            return ok;
        });
        assertSame(ok, r);
        assertEquals(List.of("slow", "fast"), asked);
    }

    @Test
    public void everySlaveTimedOutOrOfflineMeansRetry() {
        assertThrows(SlaveOfflineException.class, () -> run(List.of("a", "b"), s -> {
            if (s.equals("a")) {
                throw timeout();
            }
            throw new SlaveUnavailableException("gone");
        }));
        assertEquals(List.of("a", "b"), asked);
        assertThrows(SlaveOfflineException.class, () -> run(List.of(), s -> null));
    }

    @Test
    public void aSlaveTooOldForTheCommandIsNotRetriedUnlessAnotherOneIsOffline() throws IOException {
        SlaveAttempts.Attempt<String> attempt = s -> {
            if (s.equals("old")) {
                throw new RemoteIOException(new UnsupportedSlaveCommandException("srrSample - Operation Not Supported"));
            }
            if (s.equals("gone")) {
                throw new SlaveUnavailableException("gone");
            }
            return new AsyncResponse("1");
        };
        assertNotNull(run(List.of("old", "new"), attempt));
        assertThrows(SlaveOfflineException.class, () -> run(List.of("old", "gone"), attempt));
        assertTrue(assertThrows(UnsupportedSlaveCommandException.class, () -> run(List.of("old"), attempt))
                .getMessage().startsWith("slave old runs an older version"));
    }

    @Test
    public void malformedArchiveFailsAtOnceAndIsNotRetried() {
        IOException e = assertThrows(IOException.class, () -> run(List.of("a", "b"), s -> {
            throw new RemoteIOException(new RarFormatException("x.rar: block data runs past the end of the file"));
        }));
        assertFalse(e instanceof SlaveOfflineException);
        assertTrue(e.getMessage().startsWith("a: "));
        assertEquals(List.of("a"), asked);
    }

    @Test
    public void missingEverywhereFails() {
        IOException e = assertThrows(IOException.class, () -> run(List.of("a", "b"), s -> {
            throw new RemoteIOException(new FileNotFoundException("not here"));
        }));
        assertFalse(e instanceof SlaveOfflineException);
    }

    @Test
    public void missingOnOneAndTimedOutOnTheOtherMeansRetry() {
        assertThrows(SlaveOfflineException.class, () -> run(List.of("a", "b"), s -> {
            if (s.equals("a")) {
                throw new RemoteIOException(new FileNotFoundException("not here"));
            }
            throw timeout();
        }));
    }
}
