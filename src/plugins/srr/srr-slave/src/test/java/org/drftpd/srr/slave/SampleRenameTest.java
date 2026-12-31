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

import org.drftpd.slave.Slave;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Renames by the slave while a sample is read from a busy disk. On Windows a rename that hits an open file is refused,
 * and the master sets a slave offline whose rename fails.
 */
public class SampleRenameTest {

    @TempDir
    Path tmp;

    /** The file stays open for the given time in each read. */
    private static class SlowFile extends SampleFile {
        final long millis;
        final CountDownLatch started = new CountDownLatch(3);

        SlowFile(Path path, long millis) throws IOException {
            super(path);
            this.millis = millis;
        }

        @Override
        void read(SeekableByteChannel channel, ByteBuffer buffer) throws IOException {
            started.countDown();
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            super.read(channel, buffer);
        }
    }

    @Test
    public void noRenameFailsOnAFastDisk() throws Exception {
        renames(5, 15);
    }

    @Test
    public void noRenameFailsOnABusyDisk() throws Exception {
        // most of the time is spent waiting: each speed has its own directory, so they can run together
        CompletableFuture.allOf(start(30, 15), start(100, 10), start(250, 6)).get(2, TimeUnit.MINUTES);
    }

    private CompletableFuture<Void> start(long millis, int count) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        new Thread(() -> {
            try {
                renames(millis, count);
                done.complete(null);
            } catch (Throwable t) {
                done.completeExceptionally(t);
            }
        }, "renames " + millis).start();
        return done;
    }

    private void renames(long millis, int count) throws Exception {
        Method rename = Slave.class.getDeclaredMethod("mergeInto", File.class, File.class);
        rename.setAccessible(true);
        Path dir = Files.createDirectories(tmp.resolve(Long.toString(millis)));
        Path release = Files.createDirectories(dir.resolve("Rel-GRP"));
        Path pre = dir.resolve("PRE-GRP");
        Path sample = Files.createDirectories(release.resolve("Sample")).resolve("s.mkv");
        long size = 256L << 20;
        try (RandomAccessFile f = new RandomAccessFile(sample.toFile(), "rw")) {
            f.setLength(size);
        }
        for (int i = 0; i < count; i++) {
            SlowFile file = new SlowFile(sample, millis);
            CompletableFuture<Void> reading = CompletableFuture.runAsync(() -> assertThrows(SampleChangedException.class,
                    () -> new SampleInput(file).skip(size, null)), task -> new Thread(task).start());
            assertTrue(file.started.await(10, TimeUnit.SECONDS));
            // another moment of the read each time
            Thread.sleep(i * Math.max(7L, millis / count));
            assertFalse(reading.isDone());
            try {
                rename.invoke(null, release.toFile(), pre.toFile());
            } catch (InvocationTargetException e) {
                fail("rename " + i + " failed with " + millis + " ms per read", e.getCause());
            }
            reading.get(10, TimeUnit.SECONDS);
            Files.move(pre, release);
        }
    }
}
