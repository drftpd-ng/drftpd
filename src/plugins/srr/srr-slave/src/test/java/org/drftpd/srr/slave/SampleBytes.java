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

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/** Small containers for tests, built from the format descriptions. */
final class SampleBytes {

    private SampleBytes() {
    }

    static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        return o.toByteArray();
    }

    static byte[] hex(String s) {
        return HexFormat.of().parseHex(s.replace(" ", ""));
    }

    /** Different bytes for every seed, never a valid container. */
    static byte[] data(int seed, int length) {
        byte[] b = new byte[length];
        new java.util.Random(seed).nextBytes(b);
        return b;
    }

    static byte[] element(String id, byte[]... content) {
        byte[] c = cat(content);
        return cat(hex(id), MkvSample.vint(c.length), c);
    }

    static byte[] block(String id, int track, int flags, byte[]... content) {
        return element(id, cat(new byte[]{(byte) (0x80 | track), 0, 1, (byte) flags}, cat(content)));
    }

    /** Two tracks, simple blocks and block groups, every kind of lacing, an attachment, cues after the clusters. */
    static byte[] mkv() {
        return mkvWithSegmentSize(null);
    }

    static byte[] mkvWithSegmentSize(byte[] rawSize) {
        byte[] segment = cat(
                element("1549a966", element("2ad7b1", hex("0f4240"))),
                element("1654ae6b",
                        element("ae", element("d7", hex("01")), element("86", "V_MPEG4/ISO/AVC".getBytes())),
                        element("ae", element("d7", hex("02")), element("86", "A_AC3".getBytes()))),
                element("1941a469", element("61a7", element("466e", "font.ttf".getBytes()),
                        element("465c", data(9, 500)))),
                element("1f43b675", element("e7", hex("00")),
                        block("a3", 1, 0, data(1, 100)),
                        block("a3", 2, 0, data(2, 300)),
                        element("a0", block("a1", 1, 0, data(3, 200)), element("9b", hex("28")))),
                element("1f43b675", element("e7", hex("10")),
                        // Xiph lacing: 3 frames of 300, 5 and the rest
                        block("a3", 2, 2, hex("02 ff2d 05"), data(4, 400)),
                        // fixed lacing: 2 frames
                        block("a3", 2, 4, hex("01"), data(5, 64)),
                        // EBML lacing: 3 frames, 0x4050 = 80 bytes, then a difference
                        block("a3", 2, 6, hex("02 4050 bf"), data(6, 240))),
                element("1c53bb6b", element("bb", element("b3", hex("00")))));
        return cat(element("1a45dfa3", element("4282", "matroska".getBytes())),
                hex("18538067"), rawSize == null ? MkvSample.vint(segment.length) : rawSize, segment);
    }

    static byte[] chunk(String id, byte[]... content) {
        byte[] c = cat(content);
        return cat(id.getBytes(StandardCharsets.ISO_8859_1), le(c.length), c, new byte[c.length & 1]);
    }

    static byte[] list(String id, String type, byte[]... content) {
        return chunk(id, type.getBytes(StandardCharsets.ISO_8859_1), cat(content));
    }

    static byte[] le(int v) {
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array();
    }

    static byte[] be(int... values) {
        ByteBuffer b = ByteBuffer.allocate(4 * values.length);
        for (int v : values) {
            b.putInt(v);
        }
        return b.array();
    }

    static byte[] avi() {
        byte[] odd = chunk("01wb", data(12, 33));
        // a padding byte that is not 0 has to be kept
        odd[odd.length - 1] = 0x7f;
        return list("RIFF", "AVI ",
                list("LIST", "hdrl", chunk("avih", new byte[56]), list("LIST", "strl", chunk("strh", new byte[56]))),
                chunk("JUNK", new byte[21]),
                list("LIST", "movi", chunk("00dc", data(11, 400)), odd,
                        list("LIST", "rec ", chunk("00dc", data(13, 50)), chunk("01wb", data(14, 600)))),
                chunk("idx1", new byte[64]));
    }

    static byte[] box(String type, byte[]... content) {
        byte[] c = cat(content);
        return cat(be(8 + c.length), type.getBytes(StandardCharsets.ISO_8859_1), c);
    }

    static byte[] track(int id, byte[] stsz, byte[] stsc, byte[] offsets) {
        return box("trak", box("tkhd", be(0, 0, 0, id), new byte[68]),
                box("mdia", box("mdhd", new byte[24]), box("minf", box("stbl", box("stsd", new byte[40]),
                        stsc, stsz, offsets))));
    }

    static final byte[] MP4_VIDEO = data(21, 100 + 120 + 200 + 80);
    static final byte[] MP4_AUDIO = data(22, 40 * 5);

    /** Video in 3 chunks (2, 1 and 1 samples), audio in 2 chunks of a fixed sample size, interleaved. */
    static byte[] mp4(boolean moovFirst, byte[] mdatHeader) {
        byte[] media = cat(slice(MP4_VIDEO, 0, 220), slice(MP4_AUDIO, 0, 120), slice(MP4_VIDEO, 220, 420),
                slice(MP4_AUDIO, 120, 200), slice(MP4_VIDEO, 420, 500));
        byte[] ftyp = box("ftyp", "isom".getBytes(), be(512));
        byte[] header = mdatHeader == null ? cat(be(8 + media.length), "mdat".getBytes()) : mdatHeader;
        int moovSize = moov(0).length;
        int start = ftyp.length + header.length + (moovFirst ? moovSize : 0);
        byte[] moov = moov(start);
        return moovFirst ? cat(ftyp, moov, header, media) : cat(ftyp, header, media, moov);
    }

    private static byte[] moov(int start) {
        return box("moov", box("mvhd", new byte[100]),
                track(1, box("stsz", be(0, 0, 4, 100, 120, 200, 80)),
                        box("stsc", be(0, 2, 1, 2, 1, 2, 1, 1)),
                        box("stco", be(0, 3, start, start + 340, start + 620))),
                track(70000, box("stsz", be(0, 40, 5)),
                        box("stsc", be(0, 2, 1, 3, 1, 2, 2, 1)),
                        box("co64", be(0, 2, 0, start + 220, 0, start + 540))));
    }

    static byte[] slice(byte[] b, int from, int to) {
        return java.util.Arrays.copyOfRange(b, from, to);
    }
}
