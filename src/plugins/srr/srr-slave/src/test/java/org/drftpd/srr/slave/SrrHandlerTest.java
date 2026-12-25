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

import org.drftpd.srr.common.RarVolumeHeaders;
import org.drftpd.srr.common.SampleResult;
import org.drftpd.srr.common.SrrProtocol;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class SrrHandlerTest {

    @TempDir
    Path tmp;

    private Path root;
    private Path outside;
    private List<Path> roots;

    @BeforeEach
    public void setUp() throws IOException {
        root = Files.createDirectories(tmp.resolve("root"));
        outside = Files.createDirectories(tmp.resolve("outside"));
        Files.createDirectories(root.resolve("MOVIES/Rel-GRP"));
        Files.write(outside.resolve("secret.nfo"), "secret".getBytes());
        roots = List.of(root);
    }

    /** Marker, archive header, file header with 64 bytes of packed data, end of archive. */
    private static byte[] volume() {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(new byte[]{0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x00});
        o.writeBytes(new byte[]{0, 0, 0x73, 0, 0, 13, 0, 0, 0, 0, 0, 0, 0});
        byte[] fh = new byte[32 + 5];
        fh[2] = 0x74;
        fh[4] = (byte) 0x80;
        fh[5] = (byte) fh.length;
        fh[7] = 64;
        fh[26] = 5;
        System.arraycopy("a.mkv".getBytes(), 0, fh, 32, 5);
        o.writeBytes(fh);
        byte[] data = new byte[64];
        Arrays.fill(data, (byte) 0xD5);
        o.writeBytes(data);
        o.writeBytes(new byte[]{(byte) 0xc4, 0x3d, 0x7b, 0x00, 0x40, 0x07, 0x00});
        return o.toByteArray();
    }

    @Test
    public void readsRarHeadersBelowTheRoot() throws IOException {
        byte[] v = volume();
        Files.write(root.resolve("MOVIES/Rel-GRP/rel.rar"), v);
        RarVolumeHeaders h = SrrHandler.readRarHeaders(roots, "/MOVIES/Rel-GRP/rel.rar");
        assertEquals(RarVolumeHeaders.Status.OK, h.getStatus());
        assertEquals("rel.rar", h.getName());
        assertEquals(v.length - 64, h.getBlocks().length);
    }

    @Test
    public void searchesEveryRoot() throws IOException {
        Path root2 = Files.createDirectories(tmp.resolve("root2/MOVIES/Rel-GRP"));
        Files.write(root2.resolve("rel.nfo"), "nfo".getBytes());
        assertArrayEquals("nfo".getBytes(), SrrHandler.readStoredFile(List.of(root, tmp.resolve("root2")),
                "/MOVIES/Rel-GRP/rel.nfo", 1024));
    }

    @Test
    public void traversalIsRefused() {
        for (String path : new String[]{"/../outside/secret.nfo", "/MOVIES/../../outside/secret.nfo",
                "/MOVIES/./Rel-GRP/x", "MOVIES/x", "/", "", "/MOVIES//x", "/..\\outside\\secret.nfo",
                "/C:/Windows/win.ini", "/a\0b"}) {
            assertThrows(FileNotFoundException.class, () -> SrrHandler.readStoredFile(roots, path, 1024), path);
        }
        assertThrows(FileNotFoundException.class, () -> SrrHandler.readStoredFile(roots, null, 1024));
    }

    @Test
    public void symlinkOutsideTheRootIsRefused() throws IOException {
        Path link = root.resolve("MOVIES/Rel-GRP/link.nfo");
        try {
            Files.createSymbolicLink(link, outside.resolve("secret.nfo"));
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "symbolic links not available: " + e);
        }
        assertThrows(FileNotFoundException.class,
                () -> SrrHandler.readStoredFile(roots, "/MOVIES/Rel-GRP/link.nfo", 1024));
    }

    @Test
    public void directoriesAndMissingFilesAreRefused() {
        assertThrows(FileNotFoundException.class, () -> SrrHandler.readStoredFile(roots, "/MOVIES/Rel-GRP", 1024));
        assertThrows(FileNotFoundException.class, () -> SrrHandler.readRarHeaders(roots, "/MOVIES/Rel-GRP/no.rar"));
    }

    @Test
    public void storedFileAboveTheRequestedSizeIsRefused() throws IOException {
        Files.write(root.resolve("MOVIES/Rel-GRP/rel.nfo"), new byte[2048]);
        assertThrows(IOException.class, () -> SrrHandler.readStoredFile(roots, "/MOVIES/Rel-GRP/rel.nfo", 2047));
        assertEquals(2048, SrrHandler.readStoredFile(roots, "/MOVIES/Rel-GRP/rel.nfo", 2048).length);
        assertThrows(IOException.class, () -> SrrHandler.readStoredFile(roots, "/MOVIES/Rel-GRP/rel.nfo", 0));
    }

    @Test
    public void storedFileAboveTheHardCapIsRefusedWhateverTheMasterAsks() throws IOException {
        Path big = root.resolve("MOVIES/Rel-GRP/big.jpg");
        try (RandomAccessFile f = new RandomAccessFile(big.toFile(), "rw")) {
            f.setLength(SrrProtocol.MAX_STORED_FILE_BYTES + 1L);
        }
        assertThrows(IOException.class,
                () -> SrrHandler.readStoredFile(roots, "/MOVIES/Rel-GRP/big.jpg", Integer.MAX_VALUE));
    }

    @Test
    public void sampleBelowTheRoot() throws IOException {
        Files.createDirectories(root.resolve("MOVIES/Rel-GRP/Sample"));
        Files.write(root.resolve("MOVIES/Rel-GRP/Sample/s.mkv"), SampleBytes.mkv());
        Files.write(root.resolve("MOVIES/Rel-GRP/Sample/bad.mkv"), new byte[100]);
        Semaphore lock = new Semaphore(1);
        SampleResult r = SrrHandler.readSample(roots, "/MOVIES/Rel-GRP/Sample/s.mkv", 1 << 20, lock);
        assertEquals(SampleResult.Status.OK, r.getStatus());
        assertEquals("s.mkv", SrsReplay.mkv(r.getSrs(), SampleBytes.mkv()).fileName);

        // a file we cannot use is an answer, and gives the lock back
        r = SrrHandler.readSample(roots, "/MOVIES/Rel-GRP/Sample/bad.mkv", 1 << 20, lock);
        assertEquals(SampleResult.Status.NO_DATA, r.getStatus());
        assertNull(r.getSrs());
        assertEquals(1, lock.availablePermits());

        assertThrows(FileNotFoundException.class,
                () -> SrrHandler.readSample(roots, "/../outside/secret.nfo", 1 << 20, lock));
    }

    @Test
    public void oneSampleAtATime() throws IOException {
        Files.write(root.resolve("MOVIES/Rel-GRP/s.mkv"), SampleBytes.mkv());
        Semaphore lock = new Semaphore(0);
        assertEquals(SampleResult.Status.BUSY,
                SrrHandler.readSample(roots, "/MOVIES/Rel-GRP/s.mkv", 1 << 20, lock).getStatus());
        assertEquals(0, lock.availablePermits());
    }

    /** A retry can still give an answer: the master must not take it as final. */
    @Test
    public void aSampleThatIsMovedWhileItIsReadIsBusy() throws Exception {
        Path sample = Files.createDirectories(root.resolve("MOVIES/Rel-GRP/Sample")).resolve("s.avi");
        try (RandomAccessFile f = new RandomAccessFile(sample.toFile(), "rw")) {
            // one frame that fills the file: read in about 4 seconds
            int size = 60 << 20;
            f.write(SampleBytes.cat("RIFF".getBytes(), SampleBytes.le(size - 8), "AVI LIST".getBytes(),
                    SampleBytes.le(size - 20), "movi00dc".getBytes(), SampleBytes.le(size - 32)));
            f.setLength(size);
        }
        Semaphore lock = new Semaphore(1);
        CompletableFuture<SampleResult> reading = CompletableFuture.supplyAsync(() -> {
            try {
                return SrrHandler.readSample(roots, "/MOVIES/Rel-GRP/Sample/s.avi", 100 << 20, lock);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        Thread.sleep(500);
        assertFalse(reading.isDone(), "still reading");
        // the way the slave does it, see SlaveRenameMergeTest for the retries
        for (int attempt = 0; ; attempt++) {
            try {
                Files.move(root.resolve("MOVIES/Rel-GRP"), root.resolve("MOVIES/Pre-GRP"),
                        StandardCopyOption.ATOMIC_MOVE);
                break;
            } catch (AccessDeniedException e) {
                assertTrue(attempt < 50, "the rename was refused for a second");
                Thread.sleep(20);
            }
        }
        assertEquals(SampleResult.Status.BUSY, reading.get(10, TimeUnit.SECONDS).getStatus());
        assertEquals(1, lock.availablePermits());
    }

    @Test
    public void invalidCharactersAreACleanRefusal() {
        // '<' and '|' make Path.resolve throw InvalidPathException on Windows; elsewhere the file just does not exist
        for (String path : new String[]{"/MOVIES/a<b.nfo", "/MOVIES/a|b.nfo"}) {
            assertThrows(FileNotFoundException.class, () -> SrrHandler.readStoredFile(roots, path, 1024), path);
        }
    }

    @Test
    public void colonIsOnlyRefusedOnWindows() throws IOException {
        if (SlavePathResolver.WINDOWS) {
            assertThrows(FileNotFoundException.class, () -> SlavePathResolver.checkVfsPath("/MOVIES/a:b.nfo"));
        } else {
            Files.write(root.resolve("MOVIES/Rel-GRP/a:b.nfo"), "x".getBytes());
            assertArrayEquals("x".getBytes(), SrrHandler.readStoredFile(roots, "/MOVIES/Rel-GRP/a:b.nfo", 10));
        }
    }

    @Test
    public void craftedSizesFailTheCommandWithAnIOException() throws IOException {
        // subblock "CMT", flags 0x8000|0x0100, PACK_SIZE 0xFFFFFFFF, HIGH_PACK_SIZE 0x7FFFFFFF (review proof of concept)
        byte[] v = volume();
        byte[] sub = new byte[32 + 8 + 3];
        sub[2] = 0x7a;
        sub[3] = 0x00;
        sub[4] = (byte) 0x81;
        sub[5] = (byte) sub.length;
        sub[7] = sub[8] = sub[9] = sub[10] = (byte) 0xff;
        sub[26] = 3;
        sub[32] = sub[33] = sub[34] = (byte) 0xff;
        sub[35] = 0x7f;
        System.arraycopy("CMT".getBytes(), 0, sub, 40, 3);
        byte[] crafted = new byte[7 + 13 + sub.length];
        System.arraycopy(v, 0, crafted, 0, 20);
        System.arraycopy(sub, 0, crafted, 20, sub.length);
        Files.write(root.resolve("MOVIES/Rel-GRP/bad.rar"), crafted);
        assertThrows(IOException.class, () -> SrrHandler.readRarHeaders(roots, "/MOVIES/Rel-GRP/bad.rar"));
    }
}
