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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reads an SRS file the way a rebuild does: copies its elements, takes out the SRS blocks, and where track data was
 * removed takes it from the original at the same offset. When the result is the original again, the SRS file has
 * exactly the structure of the sample.
 */
final class SrsReplay {

    record Track(int flags, long number, long length, long matchOffset, byte[] signature) {
    }

    int fileFlags;
    String appName;
    String fileName;
    long size;
    long crc;
    final Map<Long, Track> tracks = new LinkedHashMap<>();
    byte[] rebuilt;

    private final ByteBuffer srs;
    private final byte[] original;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private SrsReplay(byte[] srs, byte[] original) {
        this.srs = ByteBuffer.wrap(srs);
        this.original = original;
    }

    static SrsReplay mkv(byte[] srs, byte[] original) {
        SrsReplay r = new SrsReplay(srs, original);
        while (r.srs.hasRemaining()) {
            r.mkvElement();
        }
        return r.done();
    }

    static SrsReplay avi(byte[] srs, byte[] original) {
        SrsReplay r = new SrsReplay(srs, original);
        while (r.srs.hasRemaining()) {
            byte[] id = r.take(4);
            byte[] rawLength = r.take(4);
            int length = ByteBuffer.wrap(rawLength).order(ByteOrder.LITTLE_ENDIAN).getInt();
            String name = new String(id, StandardCharsets.ISO_8859_1);
            if (name.equals("SRSF") || name.equals("SRST")) {
                r.srsBlock(name.equals("SRSF"), r.take(length));
                r.take(length & 1);
                continue;
            }
            r.out.writeBytes(id);
            r.out.writeBytes(rawLength);
            if (name.equals("RIFF") || name.equals("LIST")) {
                r.out.writeBytes(r.take(4));
            } else {
                if (name.matches("\\d\\d..")) {
                    r.fromOriginal(length);
                } else {
                    r.out.writeBytes(r.take(length));
                }
                r.out.writeBytes(r.take(length & 1));
            }
        }
        return r.done();
    }

    static SrsReplay mp4(byte[] srs, byte[] original) {
        SrsReplay r = new SrsReplay(srs, original);
        while (r.srs.hasRemaining()) {
            byte[] header = r.take(8);
            long size = ByteBuffer.wrap(header).getInt() & 0xffffffffL;
            String name = new String(header, 4, 4, StandardCharsets.ISO_8859_1);
            if (name.equals("SRSF") || name.equals("SRST")) {
                r.srsBlock(name.equals("SRSF"), r.take((int) size - 8));
                continue;
            }
            r.out.writeBytes(header);
            long length = size - 8;
            if (size == 1) {
                byte[] wide = r.take(8);
                r.out.writeBytes(wide);
                length = ByteBuffer.wrap(wide).getLong() - 16;
            } else if (size == 0) {
                length = name.equals("mdat") ? original.length - r.out.size() : 0;
            }
            if (name.equals("mdat")) {
                r.fromOriginal(length);
            } else {
                r.out.writeBytes(r.take((int) length));
            }
        }
        return r.done();
    }

    private SrsReplay done() {
        rebuilt = out.toByteArray();
        return this;
    }

    private byte[] take(int n) {
        byte[] b = new byte[n];
        srs.get(b);
        return b;
    }

    private void fromOriginal(long n) {
        out.write(original, out.size(), (int) n);
    }

    private void srsBlock(boolean file, byte[] data) {
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int flags = b.getShort();
        if (file) {
            fileFlags = flags;
            appName = string(b);
            fileName = string(b);
            size = b.getLong();
            crc = b.getInt() & 0xffffffffL;
        } else {
            long number = (flags & 8) != 0 ? b.getInt() & 0xffffffffL : b.getShort() & 0xffff;
            long length = b.getInt() & 0xffffffffL;
            long offset = b.getLong();
            byte[] signature = new byte[b.getShort()];
            b.get(signature);
            tracks.put(number, new Track(flags, number, length, offset, signature));
        }
        if (b.hasRemaining()) {
            throw new IllegalStateException(b.remaining() + " bytes left in an SRS block");
        }
    }

    private static String string(ByteBuffer b) {
        byte[] s = new byte[b.getShort()];
        b.get(s);
        return new String(s, StandardCharsets.UTF_8);
    }

    private void mkvElement() {
        int start = srs.position();
        int idSize = Integer.numberOfLeadingZeros(srs.get(start) & 0xff) - 23;
        String id = java.util.HexFormat.of().formatHex(take(idSize));
        long length = vint();
        byte[] header = Arrays.copyOfRange(srs.array(), start, srs.position());
        switch (id) {
            case "1f697576" -> {
                int end = srs.position() + (int) length;
                while (srs.position() < end) {
                    String child = java.util.HexFormat.of().formatHex(take(2));
                    srsBlock(child.equals("6a75"), take((int) vint()));
                }
            }
            case "18538067", "1f43b675", "a0", "1941a469", "61a7" -> out.writeBytes(header);
            case "465c" -> {
                out.writeBytes(header);
                fromOriginal(length);
            }
            case "a1", "a3" -> {
                int blockStart = srs.position();
                vint();
                take(2);
                int lacing = take(1)[0] & 6;
                if (lacing != 0) {
                    int frames = (take(1)[0] & 0xff) + 1;
                    for (int i = 0; i < frames - 1 && lacing != 4; i++) {
                        if (lacing == 6) {
                            vint();
                        } else {
                            while (take(1)[0] == -1) {
                                // Xiph size
                            }
                        }
                    }
                }
                int blockHeader = srs.position() - blockStart;
                out.writeBytes(header);
                out.write(srs.array(), blockStart, blockHeader);
                fromOriginal(length - blockHeader);
            }
            default -> {
                out.writeBytes(header);
                out.writeBytes(take((int) length));
            }
        }
    }

    private long vint() {
        int first = srs.get() & 0xff;
        int size = Integer.numberOfLeadingZeros(first) - 23;
        long value = first & (0xff >> size);
        for (int i = 1; i < size; i++) {
            value = value << 8 | srs.get() & 0xff;
        }
        return value;
    }
}
