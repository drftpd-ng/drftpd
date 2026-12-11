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

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;

/**
 * Crafts RAR 4 blocks byte by byte from the RAR technical note 4.00 for the tests. Each method returns the block
 * header ("head") and, separately, the data that follows it, so tests know exactly which bytes an SRR must keep.
 */
final class Rar4Bytes {

    /** Fill byte of packed file data: an SRR must never contain a run of it. */
    static final byte PACKED = (byte) 0xD5;
    /** Fill byte of recovery record data. */
    static final byte RECOVERY = (byte) 0xEE;

    static final byte[] MARKER = {0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x00};
    static final byte[] END = {(byte) 0xc4, 0x3d, 0x7b, 0x00, 0x40, 0x07, 0x00};

    private Rar4Bytes() {
    }

    /** MAIN_HEAD: HEAD_CRC, 0x73, HEAD_FLAGS, HEAD_SIZE=13, RESERVED1 (2), RESERVED2 (4). */
    static byte[] main(int flags) {
        Out o = new Out();
        o.u8(0x73).u16(flags).u16(13).u16(0).u32(0);
        return o.withCrc();
    }

    /**
     * FILE_HEAD (type 0x74) or subblock (type 0x7a, same layout): PACK_SIZE, UNP_SIZE, HOST_OS, FILE_CRC, FTIME,
     * UNP_VER, METHOD, NAME_SIZE, ATTR, [HIGH_PACK_SIZE, HIGH_UNP_SIZE], FILE_NAME.
     */
    static byte[] fileLike(int type, int flags, String name, long packSize, long unpSize) {
        byte[] n = name.getBytes(StandardCharsets.ISO_8859_1);
        boolean large = (flags & 0x100) != 0;
        int headSize = 32 + (large ? 8 : 0) + n.length;
        Out o = new Out();
        o.u8(type).u16(flags | 0x8000).u16(headSize)
                .u32(packSize & 0xffffffffL).u32(unpSize & 0xffffffffL)
                .u8(2).u32(0x12345678L).u32(0x4a2b3c4dL).u8(29).u8(0x30)
                .u16(n.length).u32(0x20);
        if (large) {
            o.u32(packSize >>> 32).u32(unpSize >>> 32);
        }
        o.bytes(n);
        return o.withCrc();
    }

    static byte[] file(int flags, String name, long packSize) {
        return fileLike(0x74, flags, name, packSize, packSize);
    }

    static byte[] sub(String name, int dataSize) {
        return fileLike(0x7a, 0, name, dataSize, dataSize);
    }

    /** Old style recovery record (0x78) with ADD_SIZE: header of 20 bytes, data not part of HEAD_SIZE. */
    static byte[] oldRecovery(int dataSize) {
        Out o = new Out();
        o.u8(0x78).u16(0x8000).u16(20).u32(dataSize).bytes("Protect+".getBytes(StandardCharsets.ISO_8859_1)).u8(1);
        return o.withCrc();
    }

    /** Old style comment (0x75): the comment is inside HEAD_SIZE. */
    static byte[] oldComment(String text) {
        byte[] t = text.getBytes(StandardCharsets.ISO_8859_1);
        Out o = new Out();
        o.u8(0x75).u16(0).u16(13 + t.length).u16(t.length).u8(29).u8(0x30).u16(0xbeef).bytes(t);
        return o.withCrc();
    }

    static byte[] fill(byte value, int size) {
        byte[] b = new byte[size];
        Arrays.fill(b, value);
        return b;
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.write(p, 0, p.length);
        }
        return out.toByteArray();
    }

    /** @return true if data holds a run of at least 8 bytes equal to value */
    static boolean containsRun(byte[] data, byte value) {
        int run = 0;
        for (byte b : data) {
            run = b == value ? run + 1 : 0;
            if (run >= 8) {
                return true;
            }
        }
        return false;
    }

    private static final class Out {
        private final ByteArrayOutputStream _b = new ByteArrayOutputStream();

        Out u8(int v) {
            _b.write(v & 0xff);
            return this;
        }

        Out u16(int v) {
            return u8(v).u8(v >>> 8);
        }

        Out u32(long v) {
            return u16((int) (v & 0xffff)).u16((int) ((v >>> 16) & 0xffff));
        }

        Out bytes(byte[] b) {
            _b.write(b, 0, b.length);
            return this;
        }

        /** Prepends HEAD_CRC: low 16 bits of the CRC32 of the header from HEAD_TYPE on. */
        byte[] withCrc() {
            byte[] body = _b.toByteArray();
            CRC32 crc = new CRC32();
            crc.update(body);
            int c = (int) crc.getValue();
            byte[] out = new byte[body.length + 2];
            out[0] = (byte) c;
            out[1] = (byte) (c >>> 8);
            System.arraycopy(body, 0, out, 2, body.length);
            return out;
        }
    }
}
