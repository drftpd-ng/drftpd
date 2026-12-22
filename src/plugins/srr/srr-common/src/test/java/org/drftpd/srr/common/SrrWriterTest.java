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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.drftpd.srr.common.Rar4Bytes.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks SRR files against the SRR format description 0.2: a reader written from sections X and XI walks the output
 * and every field is checked.
 */
public class SrrWriterTest {

    @TempDir
    Path tmp;

    /** One block as read by the spec reader. */
    private record Block(int type, int flags, int headSize, String name, byte[] data) {
    }

    @Test
    public void headerBlock() {
        byte[] srr = new SrrWriter("DrFTPD 5").toByteArray();
        // 69 69 69, flags 0x0001, HEAD_SIZE 7+2+8, APP_NAME_SIZE 8, "DrFTPD 5"
        assertArrayEquals(concat(new byte[]{0x69, 0x69, 0x69, 0x01, 0x00, 17, 0, 8, 0},
                "DrFTPD 5".getBytes(StandardCharsets.US_ASCII)), srr);
    }

    @Test
    public void emptyAppNameGivesTheMinimalReSceneHeader() {
        assertArrayEquals(new byte[]{0x69, 0x69, 0x69, 0x01, 0x00, 9, 0, 0, 0}, new SrrWriter("").toByteArray());
    }

    @Test
    public void storedFileBlock() {
        byte[] data = "; sfv\r\nx.rar 01234567\r\n".getBytes(StandardCharsets.US_ASCII);
        byte[] srr = new SrrWriter("").storedFile("x.sfv", data).toByteArray();
        byte[] block = new byte[srr.length - 9];
        System.arraycopy(srr, 9, block, 0, block.length);
        // 6A 6A 6A, flags 0x8000, HEAD_SIZE 7+4+2+5, ADD_SIZE, NAME_SIZE 5, "x.sfv", data
        byte[] head = {0x6a, 0x6a, 0x6a, 0x00, (byte) 0x80, 18, 0, (byte) data.length, 0, 0, 0, 5, 0};
        assertArrayEquals(concat(head, "x.sfv".getBytes(StandardCharsets.US_ASCII), data), block);
    }

    @Test
    public void rarFileBlockUsesSlashesAndUtf8() {
        byte[] srr = new SrrWriter("").rarVolume("CD1\\é.rar", new byte[0], true).toByteArray();
        byte[] name = "CD1/é.rar".getBytes(StandardCharsets.UTF_8);
        byte[] head = {0x71, 0x71, 0x71, 0x01, 0x00, (byte) (9 + name.length), 0, (byte) name.length, 0};
        byte[] block = new byte[srr.length - 9];
        System.arraycopy(srr, 9, block, 0, block.length);
        assertArrayEquals(concat(head, name), block);
    }

    @Test
    public void rarFileBlockWithoutRecoveryRemovedHasNoFlag() {
        byte[] srr = new SrrWriter("").rarVolume("x.rar", new byte[0], false).toByteArray();
        assertEquals(0, srr[9 + 3]);
        assertEquals(0, srr[9 + 4]);
    }

    @Test
    public void fullSrrFollowsTheSpecLayout() throws IOException {
        byte[] v1 = concat(MARKER, main(0x0001 | 0x0100 | 0x0040), file(0x02, "movie.mkv", 4000),
                fill(PACKED, 4000), sub("RR", 300), fill(RECOVERY, 300), END);
        byte[] v2 = concat(MARKER, main(0x0001 | 0x0040), file(0x01, "movie.mkv", 1500), fill(PACKED, 1500),
                sub("CMT", 4), "note".getBytes(StandardCharsets.US_ASCII), END, new byte[3]);
        byte[] sfv = "x.rar 11111111\r\nx.r00 22222222\r\n".getBytes(StandardCharsets.US_ASCII);
        byte[] nfo = "nfo text".getBytes(StandardCharsets.US_ASCII);

        RarVolumeHeaders h1 = walk("x.rar", v1);
        RarVolumeHeaders h2 = walk("x.r00", v2);
        assertTrue(h1.isRecoveryRemoved());
        assertFalse(h2.isRecoveryRemoved());
        byte[] srr = new SrrWriter("DrFTPD")
                .storedFile("x.nfo", nfo)
                .storedFile("x.sfv", sfv)
                .rarVolume("x.rar", h1.getBlocks(), h1.isRecoveryRemoved())
                .rarVolume("x.r00", h2.getBlocks(), h2.isRecoveryRemoved())
                .toByteArray();

        assertFalse(containsRun(srr, PACKED));
        assertFalse(containsRun(srr, RECOVERY));

        List<Block> blocks = readSpec(srr);
        int[] types = blocks.stream().mapToInt(Block::type).toArray();
        assertArrayEquals(new int[]{0x69, 0x6a, 0x6a,
                0x71, 0x72, 0x73, 0x74, 0x7a, 0x7b,
                0x71, 0x72, 0x73, 0x74, 0x7a, 0x7b, 0x6c}, types);
        assertEquals("DrFTPD", blocks.get(0).name());
        assertEquals("x.nfo", blocks.get(1).name());
        assertArrayEquals(nfo, blocks.get(1).data());
        assertEquals("x.sfv", blocks.get(2).name());
        assertArrayEquals(sfv, blocks.get(2).data());
        assertEquals("x.rar", blocks.get(3).name());
        assertEquals(0x0001, blocks.get(3).flags());
        assertEquals(0, blocks.get(7).data().length, "RR data removed");
        assertEquals("x.r00", blocks.get(9).name());
        assertEquals(0, blocks.get(9).flags(), "no recovery record in this volume");
        assertEquals("note", new String(blocks.get(13).data(), StandardCharsets.US_ASCII));
        assertArrayEquals(new byte[3], blocks.get(15).data());
    }

    private RarVolumeHeaders walk(String name, byte[] volume) throws IOException {
        Path file = tmp.resolve(name);
        Files.write(file, volume);
        try (SeekableByteChannel ch = Files.newByteChannel(file)) {
            return RarBlockWalker.walk(ch, name);
        }
    }

    /**
     * SRR reader following "X. SRR archive processing": file headers (0x74), old subblocks (0x77) and old recovery
     * records (0x78) have no data in an SRR; a recovery record subblock (0x7a "RR") has none when its SRR RAR File
     * Block has flag 0x0001; other blocks are HEAD_SIZE bytes plus ADD_SIZE bytes when HEAD_FLAGS has 0x8000.
     */
    private static List<Block> readSpec(byte[] srr) {
        List<Block> blocks = new ArrayList<>();
        int pos = 0;
        boolean recoveryRemoved = false;
        while (pos < srr.length) {
            int type = srr[pos + 2] & 0xff;
            int flags = RarBlockWalker.u16(srr, pos + 3);
            int headSize = RarBlockWalker.u16(srr, pos + 5);
            assertTrue(headSize >= 7);
            if (type == 0x69 || type == 0x6a || type == 0x71 || type == 0x6c) {
                assertEquals(type, srr[pos] & 0xff, "HEAD_CRC of an SRR block repeats the type");
                assertEquals(type, srr[pos + 1] & 0xff);
            }
            if (type == 0x72) {
                assertEquals(0x6152, RarBlockWalker.u16(srr, pos));
            }
            if (pos == 0) {
                assertEquals(0x69, type, "an SRR starts with its header block");
            }
            String name = null;
            long add = (flags & 0x8000) != 0 && type != 0x72 ? RarBlockWalker.u32(srr, pos + 7) : 0;
            int nameOffset;
            switch (type) {
                case 0x69:
                    name = string(srr, pos + 9, RarBlockWalker.u16(srr, pos + 7));
                    assertEquals(9 + name.length(), headSize);
                    break;
                case 0x6a:
                    assertEquals(0x8000, flags & 0x8000);
                    name = string(srr, pos + 13, RarBlockWalker.u16(srr, pos + 11));
                    break;
                case 0x71:
                    name = string(srr, pos + 9, RarBlockWalker.u16(srr, pos + 7));
                    recoveryRemoved = (flags & 0x0001) != 0;
                    break;
                case 0x6c:
                    assertEquals(11, headSize);
                    break;
                case 0x74:
                case 0x7a:
                    nameOffset = pos + 32 + ((flags & 0x100) != 0 ? 8 : 0);
                    name = string(srr, nameOffset, RarBlockWalker.u16(srr, pos + 26));
                    break;
                default:
                    break;
            }
            boolean noData = type == 0x74 || type == 0x77 || type == 0x78
                    || (type == 0x7a && "RR".equals(name) && recoveryRemoved);
            int dataLength = noData ? 0 : (int) add;
            byte[] data = new byte[dataLength];
            System.arraycopy(srr, pos + headSize, data, 0, dataLength);
            blocks.add(new Block(type, flags, headSize, name, data));
            pos += headSize + dataLength;
        }
        assertEquals(srr.length, pos);
        return blocks;
    }

    private static String string(byte[] b, int off, int len) {
        return new String(b, off, len, StandardCharsets.UTF_8);
    }
}
