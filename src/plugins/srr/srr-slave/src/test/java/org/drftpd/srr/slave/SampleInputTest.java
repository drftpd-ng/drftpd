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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** The read rate and the time limit, with a clock that only moves when the reader sleeps. */
public class SampleInputTest {

    private static final int SIZE = 1024 * 1024;

    @TempDir
    Path tmp;

    private Path file;
    private SeekableByteChannel channel;
    private final AtomicLong clock = new AtomicLong();

    @BeforeEach
    public void setUp() throws IOException {
        file = tmp.resolve("x");
        Files.write(file, new byte[SIZE]);
        channel = Files.newByteChannel(file, StandardOpenOption.READ);
    }

    @AfterEach
    public void tearDown() throws IOException {
        channel.close();
    }

    private SampleInput input(long bytesPerSecond, long timeoutSeconds) throws IOException {
        return new SampleInput(channel, bytesPerSecond, TimeUnit.SECONDS.toNanos(timeoutSeconds), clock::get,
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
        assertThrows(SampleException.class, in::finish);
    }

    @Test
    public void interruptEndsTheRead() throws IOException {
        SampleInput in = new SampleInput(channel, 1, Long.MAX_VALUE, clock::get, n -> {
            throw new InterruptedException();
        });
        assertThrows(IOException.class, () -> in.skip(SIZE, null));
        assertTrue(Thread.interrupted());
    }
}
