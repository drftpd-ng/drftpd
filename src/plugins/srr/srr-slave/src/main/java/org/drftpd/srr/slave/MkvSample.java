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

import java.io.IOException;

/**
 * Matroska samples, from RFC 8794 (EBML) and RFC 9559 (Matroska). The SRS file is the sample without the frame data
 * of its blocks and without attached files, and with a ReSample element as first child of the segment.
 * <p>
 * Elements are walked one after the other, stepping into the few that can hold blocks, track numbers or attachments:
 * nothing is nested in memory, whatever the file claims.
 */
final class MkvSample implements SampleContainer {

    static final int ID_EBML = 0x1A45DFA3;
    private static final int ID_SEGMENT = 0x18538067;
    private static final int ID_CLUSTER = 0x1F43B675;
    private static final int ID_BLOCK_GROUP = 0xA0;
    private static final int ID_BLOCK = 0xA1;
    private static final int ID_SIMPLE_BLOCK = 0xA3;
    private static final int ID_TRACKS = 0x1654AE6B;
    private static final int ID_TRACK_ENTRY = 0xAE;
    private static final int ID_TRACK_NUMBER = 0xD7;
    private static final int ID_ATTACHMENTS = 0x1941A469;
    private static final int ID_ATTACHED_FILE = 0x61A7;
    private static final int ID_FILE_DATA = 0x465C;

    /** SRS elements: ReSample "\x1Fiuv" with the children ReSampleFile "ju" and ReSampleTrack "ku". */
    private static final byte[] ID_RESAMPLE = {0x1F, 0x69, 0x75, 0x76};
    private static final byte[] ID_RESAMPLE_FILE = {0x6A, 0x75};
    private static final byte[] ID_RESAMPLE_TRACK = {0x6B, 0x75};

    private static final int LACING_NONE = 0;
    private static final int LACING_XIPH = 1;
    private static final int LACING_FIXED = 2;

    @Override
    public void walk(SampleInput in, SrsOutput out) throws IOException {
        while (in.remaining() > 0) {
            long offset = in.position();
            int id = readId(in, out);
            if (offset == 0 && id != ID_EBML) {
                throw new SampleException("no EBML header");
            }
            long length = readVint(in, out);
            if (length < 0 && id != ID_SEGMENT) {
                throw new SampleException("unsupported: element of unknown size at offset " + offset);
            }
            if (length > in.remaining()) {
                throw new SampleException("truncated: element at offset " + offset + " runs past the end of the file");
            }
            switch (id) {
                case ID_SEGMENT -> out.markInsertPoint("segment");
                case ID_CLUSTER, ID_BLOCK_GROUP, ID_TRACKS, ID_TRACK_ENTRY, ID_ATTACHMENTS, ID_ATTACHED_FILE -> {
                    // step into it: the next element read is its first child
                }
                case ID_BLOCK, ID_SIMPLE_BLOCK -> block(in, out, offset, length);
                case ID_FILE_DATA -> in.skip(length, null);
                case ID_TRACK_NUMBER -> {
                    int before = out.size();
                    if (length < 1 || length > 8) {
                        throw new SampleException("bad track number at offset " + offset);
                    }
                    in.copy(length, out);
                    out.track(unsigned(out.tail(before)));
                }
                default -> in.copy(length, out);
            }
        }
    }

    private static void block(SampleInput in, SrsOutput out, long offset, long length) throws IOException {
        long end = in.position() + length;
        long number = readVint(in, out);
        copyByte(in, out);
        copyByte(in, out);
        int lacing = (copyByte(in, out) >> 1) & 3;
        if (lacing != LACING_NONE) {
            // The frame sizes at the start of a laced block are part of its header
            int frames = copyByte(in, out) + 1;
            if (lacing == LACING_XIPH) {
                for (int i = 0; i < frames - 1; i++) {
                    while (copyByte(in, out) == 0xff) {
                        // a size is a run of 255 and a last byte below it
                    }
                }
            } else if (lacing != LACING_FIXED) {
                if (frames == 1) {
                    throw new SampleException("unsupported: EBML lacing with one frame at offset " + offset);
                }
                for (int i = 0; i < frames - 1; i++) {
                    readVint(in, out);
                }
            }
        }
        long data = end - in.position();
        if (data < 0) {
            throw new SampleException("block at offset " + offset + " shorter than its header");
        }
        SampleTrack track = out.track(number);
        track.addDataLength(data);
        if (track.missingSignature() > 0) {
            byte[] head = in.take((int) Math.min(data, SampleTrack.MAX_BLOCK_SIGNATURE));
            track.addBlockSignature(head, data);
            data -= head.length;
        }
        in.skip(data, null);
    }

    private static int readId(SampleInput in, SrsOutput out) throws IOException {
        long offset = in.position();
        int first = copyByte(in, out);
        int size = Integer.numberOfLeadingZeros(first) - 24 + 1;
        if (size > 4) {
            throw new SampleException("bad element ID at offset " + offset);
        }
        int id = first;
        for (int i = 1; i < size; i++) {
            id = id << 8 | copyByte(in, out);
        }
        return id;
    }

    /** @return the value of a variable size integer, or -1 when all its bits are set ("unknown size") */
    private static long readVint(SampleInput in, SrsOutput out) throws IOException {
        long offset = in.position();
        int first = copyByte(in, out);
        int size = Integer.numberOfLeadingZeros(first) - 24 + 1;
        if (size > 8) {
            throw new SampleException("bad element size at offset " + offset);
        }
        long value = first & (0xff >> size);
        for (int i = 1; i < size; i++) {
            value = value << 8 | copyByte(in, out);
        }
        return value == (1L << 7 * size) - 1 ? -1 : value;
    }

    private static int copyByte(SampleInput in, SrsOutput out) throws IOException {
        int b = in.read();
        out.write(b);
        return b;
    }

    private static long unsigned(byte[] data) {
        long value = 0;
        for (byte b : data) {
            value = value << 8 | b & 0xff;
        }
        return value;
    }

    @Override
    public byte[] blocks(byte[] fileData, Iterable<SampleTrack> tracks) {
        SrsOutput.Bytes children = new SrsOutput.Bytes();
        children.add(ID_RESAMPLE_FILE).add(vint(fileData.length)).add(fileData);
        for (SampleTrack track : tracks) {
            byte[] data = SrsBlocks.trackData(track);
            children.add(ID_RESAMPLE_TRACK).add(vint(data.length)).add(data);
        }
        byte[] c = children.toByteArray();
        return new SrsOutput.Bytes().add(ID_RESAMPLE).add(vint(c.length)).add(c).toByteArray();
    }

    /** The shortest element size for a value; all bits set is reserved for "unknown". */
    static byte[] vint(long value) {
        int size = 1;
        while (value >= (1L << 7 * size) - 1) {
            size++;
        }
        long coded = value | 1L << 7 * size;
        byte[] b = new byte[size];
        for (int i = size - 1; i >= 0; i--) {
            b[i] = (byte) coded;
            coded >>>= 8;
        }
        return b;
    }
}
