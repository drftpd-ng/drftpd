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
package org.drftpd.master.io;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public class AtomicFilesTest {

    @TempDir
    Path _dir;

    /** Refuses the first moves, like Windows while another program has the target open. */
    private static final class Refusing implements AtomicFiles.Mover {
        private final int _refusals;
        private final IOException _error;
        private int _calls;

        private Refusing(int refusals, IOException error) {
            _refusals = refusals;
            _error = error;
        }

        @Override
        public void move(Path temp, Path target) throws IOException {
            if (_calls++ < _refusals) {
                throw _error;
            }
        }
    }

    private void replace(boolean windows, Refusing mover) throws IOException {
        AtomicFiles.replace(_dir.resolve("new"), _dir.resolve("target"), windows, mover);
    }

    @Test
    public void testTriesAgainOnWindows() throws Exception {
        Refusing mover = new Refusing(3, new AccessDeniedException("target"));
        replace(true, mover);
        assertEquals(4, mover._calls);
    }

    @Test
    public void testGivesUpAfterTheLastDelay() {
        AccessDeniedException error = new AccessDeniedException("target");
        Refusing mover = new Refusing(Integer.MAX_VALUE, error);
        assertSame(error, assertThrows(AccessDeniedException.class, () -> replace(true, mover)));
        assertEquals(AtomicFiles.RETRY_DELAYS.length + 1, mover._calls);
    }

    @Test
    public void testOnlyOneAttemptElsewhere() {
        Refusing mover = new Refusing(1, new AccessDeniedException("target"));
        assertThrows(AccessDeniedException.class, () -> replace(false, mover));
        assertEquals(1, mover._calls);
    }

    @Test
    public void testOtherErrorsAreNotTriedAgain() {
        Refusing mover = new Refusing(1, new NoSuchFileException("new"));
        assertThrows(NoSuchFileException.class, () -> replace(true, mover));
        assertEquals(1, mover._calls);
    }

    @Test
    public void testDirectoryInTheWayIsNotTriedAgain() throws Exception {
        Files.createDirectory(_dir.resolve("target"));
        Refusing mover = new Refusing(1, new AccessDeniedException("target"));
        assertThrows(AccessDeniedException.class, () -> replace(true, mover));
        assertEquals(1, mover._calls);
    }

    @Test
    public void testInterruptEndsTheAttempts() {
        Refusing mover = new Refusing(Integer.MAX_VALUE, new AccessDeniedException("target"));
        Thread.currentThread().interrupt();
        try {
            assertThrows(AccessDeniedException.class, () -> replace(true, mover));
        } finally {
            assertTrue(Thread.interrupted(), "the interrupt must be kept for the caller");
        }
        assertEquals(1, mover._calls);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    public void testFileOpenInAnotherThreadIsReplacedOnceClosed() throws Exception {
        Path target = Files.writeString(_dir.resolve("bob.json"), "old");
        Path temp = Files.writeString(_dir.resolve("bob.tmp"), "new");
        InputStream reader = Files.newInputStream(target);
        CompletableFuture<Void> closed = CompletableFuture.runAsync(() -> {
            try {
                reader.close();
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }, CompletableFuture.delayedExecutor(100, TimeUnit.MILLISECONDS));
        AtomicFiles.replace(temp, target);
        closed.get(10, TimeUnit.SECONDS);
        assertEquals("new", Files.readString(target));
        assertFalse(Files.exists(temp));
    }
}
