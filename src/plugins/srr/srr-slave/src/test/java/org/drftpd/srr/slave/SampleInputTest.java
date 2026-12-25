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
package org.drftpd.srr.slave;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** The read rate and the time limit, with a clock that only moves when the reader sleeps. */
public class SampleInputTest {

    private static final int SIZE = 16 * 1024 * 1024;

    @TempDir
    Path tmp;

    private Path file;
    private final AtomicLong clock = new AtomicLong();

    @BeforeEach
    public void setUp() throws IOException {
        file = tmp.resolve("x");
        Files.write(file, new byte[SIZE]);
    }

    private SampleInput input(long bytesPerSecond, long timeoutSeconds) throws IOException {
        return new SampleInput(new SampleFile(file), bytesPerSecond, TimeUnit.SECONDS.toNanos(timeoutSeconds), clock::get,
                clock::addAndGet);
    }

    @Test
    public void readsAtTheGivenRate() throws IOException {
        SampleInput in = input(SIZE / 4, 60);
        in.skip(SIZE, null);
        in.finish();
        double seconds = clock.get() / 1e9;
        assertTrue(seconds > 3.5 && seconds <= 4, seconds + " s for a file of 4 s");
    }

    /** A read that takes longer than the rate allows is followed by the same time with the file closed. */
    @Test
    public void aSlowDiskHalvesTheSpeedAndKeepsTheReadsShort() throws IOException {
        int[] largest = new int[1];
        SampleFile slow = new SampleFile(file) {
            @Override
            void read(SeekableByteChannel channel, ByteBuffer buffer) throws IOException {
                largest[0] = Math.max(largest[0], buffer.remaining());
                // 2 MiB per second
                clock.addAndGet((long) (buffer.remaining() * 1e9 / (2 << 20)));
                super.read(channel, buffer);
            }
        };
        SampleInput in = new SampleInput(slow, 16 << 20, Long.MAX_VALUE, clock::get, clock::addAndGet);
        in.skip(SIZE, null);
        in.finish();
        double seconds = clock.get() / 1e9;
        assertTrue(seconds > 15.5 && seconds <= 16.1, seconds + " s, 8 of them reading");
        assertEquals(256 * 1024, largest[0], "125 ms: neither longer nor shorter reads");
    }

    @Test
    public void givesUpAfterTheTimeLimit() throws IOException {
        SampleInput in = input(SIZE / 100, 10);
        assertTrue(assertThrows(SampleException.class, () -> in.skip(SIZE, null)).getMessage().contains("too long"));
        assertTrue(clock.get() < TimeUnit.SECONDS.toNanos(20));
    }

    @Test
    public void aFileThatGrowsIsRefused() throws IOException {
        SampleInput in = input(SIZE, 60);
        in.skip(SIZE, null);
        Files.write(file, new byte[1], StandardOpenOption.APPEND);
        assertThrows(SampleChangedException.class, in::finish);
    }

    @Test
    public void aFileThatIsWrittenToWhileReadingEndsTheRead() throws IOException {
        SampleInput in = new SampleInput(new SampleFile(file), SIZE, Long.MAX_VALUE, clock::get, n -> {
            try {
                // same size, other content
                Files.write(file, new byte[]{1}, StandardOpenOption.WRITE);
                Files.setLastModifiedTime(file, FileTime.fromMillis(1_000_000));
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        assertThrows(SampleChangedException.class, () -> in.skip(SIZE, null));
    }

    /** What a PRE or a nuke does on the slave. With the file open, Windows refuses it. */
    @Test
    public void theReleaseCanBeRenamedWhileASampleIsRead() throws IOException {
        Path release = Files.createDirectories(tmp.resolve("Rel-GRP"));
        Files.createDirectories(release.resolve("Sample"));
        Path sample = Files.move(file, release.resolve("Sample/s.mkv"));
        if (File.separatorChar == '\\') {
            try (SeekableByteChannel open = Files.newByteChannel(sample, StandardOpenOption.READ)) {
                assertTrue(open.isOpen());
                assertThrows(AccessDeniedException.class, () -> Files.move(release, tmp.resolve("PRE-GRP"),
                        StandardCopyOption.ATOMIC_MOVE));
            }
        }
        SampleInput in = new SampleInput(new SampleFile(sample), SIZE, Long.MAX_VALUE, clock::get, n -> {
            clock.addAndGet(n);
            try {
                Files.move(release, tmp.resolve("PRE-GRP"), StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                throw new AssertionError("the rename was refused", e);
            }
        });
        assertThrows(SampleChangedException.class, () -> in.skip(SIZE, null));
        assertTrue(Files.exists(tmp.resolve("PRE-GRP/Sample/s.mkv")));
    }

    @Test
    public void interruptEndsTheRead() throws IOException {
        SampleInput in = new SampleInput(new SampleFile(file), 1, Long.MAX_VALUE, clock::get, n -> {
            throw new InterruptedException();
        });
        assertThrows(IOException.class, () -> in.skip(SIZE, null));
        assertTrue(Thread.interrupted());
    }
}
