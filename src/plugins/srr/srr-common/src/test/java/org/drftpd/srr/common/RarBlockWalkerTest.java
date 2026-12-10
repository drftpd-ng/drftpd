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
package org.drftpd.srr.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.drftpd.srr.common.Rar4Bytes.*;
import static org.junit.jupiter.api.Assertions.*;

public class RarBlockWalkerTest {

    @TempDir
    Path tmp;

    private RarVolumeHeaders walk(String name, byte[] volume) throws IOException {
        Path file = tmp.resolve(name);
        Files.write(file, volume);
        try (SeekableByteChannel ch = Files.newByteChannel(file)) {
            return RarBlockWalker.walk(ch, name);
        }
    }

    @Test
    public void multiVolumeKeepsHeadersOnly() throws IOException {
        // 3 volumes, new naming, one file split across them (0x02 continued in next, 0x01 continued from previous)
        int[] fileFlags = {0x02, 0x01 | 0x02, 0x01};
        int[] mainFlags = {0x0001 | 0x0010 | 0x0100, 0x0001 | 0x0010, 0x0001 | 0x0010};
        for (int v = 0; v < 3; v++) {
            byte[] main = main(mainFlags[v]);
            byte[] fh = file(fileFlags[v], "movie.mkv", 5000 + v);
            byte[] volume = concat(MARKER, main, fh, fill(PACKED, 5000 + v), END);
            RarVolumeHeaders h = walk("x.part" + (v + 1) + ".rar", volume);
            assertEquals(RarVolumeHeaders.Status.OK, h.getStatus());
            assertEquals(volume.length, h.getSize());
            assertArrayEquals(concat(MARKER, main, fh, END), h.getBlocks());
            assertFalse(containsRun(h.getBlocks(), PACKED));
            assertFalse(h.isRecoveryRemoved());
        }
    }

    @Test
    public void newStyleRecoveryRecordDataIsLeftOut() throws IOException {
        byte[] main = main(0x0001 | 0x0040);
        byte[] fh = file(0x02, "movie.mkv", 3000);
        byte[] rr = sub("RR", 700);
        byte[] volume = concat(MARKER, main, fh, fill(PACKED, 3000), rr, fill(RECOVERY, 700), END);
        RarVolumeHeaders h = walk("x.rar", volume);
        assertArrayEquals(concat(MARKER, main, fh, rr, END), h.getBlocks());
        assertTrue(h.isRecoveryRemoved());
        assertFalse(containsRun(h.getBlocks(), RECOVERY));
    }

    @Test
    public void oldStyleRecoveryRecordDataIsLeftOut() throws IOException {
        byte[] main = main(0x0001 | 0x0040);
        byte[] fh = file(0, "movie.mkv", 1000);
        byte[] rr = oldRecovery(512);
        byte[] volume = concat(MARKER, main, fh, fill(PACKED, 1000), rr, fill(RECOVERY, 512), END);
        RarVolumeHeaders h = walk("x.rar", volume);
        assertArrayEquals(concat(MARKER, main, fh, rr, END), h.getBlocks());
        assertTrue(h.isRecoveryRemoved());
    }

    @Test
    public void commentBlocksAreKeptWhole() throws IOException {
        byte[] main = main(0x0001);
        byte[] cmtData = "release comment".getBytes();
        byte[] cmt = sub("CMT", cmtData.length);
        byte[] oldCmt = oldComment("old comment");
        byte[] fh = file(0, "movie.mkv", 2048);
        byte[] volume = concat(MARKER, main, cmt, cmtData, oldCmt, fh, fill(PACKED, 2048), END);
        RarVolumeHeaders h = walk("x.rar", volume);
        assertArrayEquals(concat(MARKER, main, cmt, cmtData, oldCmt, fh, END), h.getBlocks());
        assertFalse(h.isRecoveryRemoved());
    }

    @Test
    public void largeFileFieldsAreRead() throws IOException {
        // HIGH_PACK_SIZE present (flag 0x100) but 0: the packed size is the low 32 bits
        byte[] fh = fileLike(0x74, 0x100, "big.mkv", 4096, 4096);
        byte[] volume = concat(MARKER, main(0), fh, fill(PACKED, 4096), END);
        assertArrayEquals(concat(MARKER, main(0), fh, END), walk("x.rar", volume).getBlocks());
    }

    @Test
    public void highPackSizeBeyondTheFileIsRefused() {
        byte[] fh = fileLike(0x74, 0x100, "big.mkv", (1L << 32) + 10, 0);
        byte[] volume = concat(MARKER, main(0), fh, fill(PACKED, 10), END);
        assertThrows(RarFormatException.class, () -> walk("x.rar", volume));
    }

    @Test
    public void paddingAfterEndOfArchiveIsAnSrrPaddingBlock() throws IOException {
        byte[] fh = file(0, "a.mkv", 100);
        byte[] volume = concat(MARKER, main(0), fh, fill(PACKED, 100), END, new byte[]{0, 0, 0, 0, 0});
        byte[] blocks = walk("x.rar", volume).getBlocks();
        byte[] padding = {0x6c, 0x6c, 0x6c, 0x00, (byte) 0x80, 11, 0, 5, 0, 0, 0, 0, 0, 0, 0, 0};
        assertArrayEquals(concat(MARKER, main(0), fh, END, padding), blocks);
    }

    @Test
    public void volumeWithoutEndBlockIsAccepted() throws IOException {
        byte[] fh = file(0, "a.mkv", 100);
        byte[] volume = concat(MARKER, main(0), fh, fill(PACKED, 100));
        assertArrayEquals(concat(MARKER, main(0), fh), walk("x.rar", volume).getBlocks());
    }

    @Test
    public void rar5IsReportedNotParsed() throws IOException {
        byte[] volume = concat(new byte[]{0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x01, 0x00}, fill(PACKED, 64));
        RarVolumeHeaders h = walk("x.rar", volume);
        assertEquals(RarVolumeHeaders.Status.RAR5, h.getStatus());
        assertEquals(0, h.getBlocks().length);
    }

    @Test
    public void notRar() throws IOException {
        assertEquals(RarVolumeHeaders.Status.NOT_RAR, walk("x.rar", "hello".getBytes()).getStatus());
        assertEquals(RarVolumeHeaders.Status.NOT_RAR, walk("y.rar", new byte[0]).getStatus());
    }

    @Test
    public void headSizeBelowSevenIsRefused() {
        byte[] bad = {0, 0, 0x74, 0, 0, 3, 0};
        assertThrows(RarFormatException.class, () -> walk("x.rar", concat(MARKER, main(0), bad)));
    }

    @Test
    public void hugePackSizeIsRefusedWithoutReadingIt() {
        byte[] fh = file(0, "a.mkv", 0xffffffffL);
        assertThrows(RarFormatException.class, () -> walk("x.rar", concat(MARKER, main(0), fh, fill(PACKED, 16))));
    }

    @Test
    public void truncatedHeaderIsRefused() {
        byte[] fh = file(0, "a.mkv", 10);
        byte[] cut = new byte[fh.length - 5];
        System.arraycopy(fh, 0, cut, 0, cut.length);
        assertThrows(RarFormatException.class, () -> walk("x.rar", concat(MARKER, main(0), cut)));
        assertThrows(RarFormatException.class, () -> walk("y.rar", concat(MARKER, main(0), new byte[]{1, 2, 3})));
    }

    @Test
    public void fileHeaderShorterThanItsFixedFieldsIsRefused() {
        byte[] bad = {0, 0, 0x74, 0, (byte) 0x80, 11, 0, 0, 0, 0, 0};
        assertThrows(RarFormatException.class, () -> walk("x.rar", concat(MARKER, main(0), bad)));
    }

    @Test
    public void encryptedHeadersAreRefused() {
        assertThrows(RarFormatException.class, () -> walk("x.rar", concat(MARKER, main(0x0080), END)));
    }

    @Test
    public void unknownBlockTypeIsRefused() {
        byte[] bad = {0, 0, 0x50, 0, 0, 7, 0};
        assertThrows(RarFormatException.class, () -> walk("x.rar", concat(MARKER, main(0), bad)));
    }

    @Test
    public void keptDataAboveTheVolumeLimitIsRefused() {
        int size = SrrProtocol.MAX_VOLUME_SRR_BYTES + 1;
        byte[] cmt = sub("CMT", size);
        assertThrows(RarFormatException.class,
                () -> walk("x.rar", concat(MARKER, main(0), cmt, fill((byte) 'c', size), END)));
    }

    @Test
    public void largePaddingIsRefused() {
        byte[] volume = concat(MARKER, main(0), END, new byte[SrrProtocol.MAX_PADDING_BYTES + 1]);
        assertThrows(RarFormatException.class, () -> walk("x.rar", volume));
    }

    /** Review finding: 64 bit ADD_SIZE near Long.MAX_VALUE used to overflow the bound checks. */
    @Test
    public void crafted64BitSizesAreRefusedWithoutOverflow() {
        long[] sizes = {Long.MAX_VALUE, -1L, (0x7fffffffL << 32) | 0xffffffffL, 1L << 62};
        for (long packSize : sizes) {
            // non-RR subblock: its data is kept, so the walker would try to read it
            byte[] cmt = fileLike(0x7a, 0x100, "CMT", packSize, 0);
            RarFormatException e = assertThrows(RarFormatException.class,
                    () -> walk("x.rar", concat(MARKER, main(0), cmt, fill((byte) 'c', 32))), Long.toHexString(packSize));
            assertTrue(e.getMessage().contains("past the end"), e.getMessage());
            // RR subblock and file header: data skipped, the position must not wrap around
            byte[] rr = fileLike(0x7a, 0x100, "RR", packSize, 0);
            assertThrows(RarFormatException.class, () -> walk("y.rar", concat(MARKER, main(0), rr, END)));
            byte[] fh = fileLike(0x74, 0x100, "a.mkv", packSize, 0);
            assertThrows(RarFormatException.class, () -> walk("z.rar", concat(MARKER, main(0), fh, END)));
        }
    }

    @Test
    public void oldRecoveryRecordWithHugeAddSizeIsRefused() {
        byte[] rr = oldRecovery(0);
        // ADD_SIZE = 0xFFFFFFFF
        rr[7] = rr[8] = rr[9] = rr[10] = (byte) 0xff;
        assertThrows(RarFormatException.class, () -> walk("x.rar", concat(MARKER, main(0), rr, END)));
    }

    @Test
    public void reviewProofOfConceptVolume() {
        // marker, main header, subblock "CMT" with flags 0x8000|0x0100, PACK_SIZE 0xFFFFFFFF, HIGH_PACK_SIZE 0x7FFFFFFF
        byte[] cmt = fileLike(0x7a, 0x100, "CMT", Long.MAX_VALUE, 0);
        assertThrows(RarFormatException.class, () -> walk("x.rar", concat(MARKER, main(0), cmt)));
    }
}
