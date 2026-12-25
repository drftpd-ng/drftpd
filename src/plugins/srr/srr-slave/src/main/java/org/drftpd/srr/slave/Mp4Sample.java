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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * MP4 samples, from the ISO base media file format (ISO/IEC 14496-12) and the QuickTime file format. The SRS file is
 * the sample without the content of its mdat box, and with SRSF and SRST boxes in front of that box.
 * <p>
 * Where the data of a track is only follows from the sample tables in moov, which can come after mdat: the file is
 * walked once, then the first bytes of every track are read. Supported is what those tables describe completely: one
 * mdat box holding the data of the tracks and nothing else.
 */
final class Mp4Sample implements SampleContainer {

    /** The sample tables of one track: whole boxes contents, already bounded by the limit of the output. */
    private static final class Tables {
        final SampleTrack track;
        ByteBuffer sizes;
        ByteBuffer chunks;
        ByteBuffer offsets;
        boolean wideOffsets;

        Tables(SampleTrack track) {
            this.track = track;
        }
    }

    private final List<Tables> _tables = new ArrayList<>();
    private long _mediaBytes;

    @Override
    public void walk(SampleInput in, SrsOutput out) throws IOException {
        while (in.remaining() > 0) {
            long offset = in.position();
            int before = out.size();
            in.copy(8, out);
            byte[] header = out.tail(before);
            String type = new String(header, 4, 4, StandardCharsets.ISO_8859_1);
            long size = u32(ByteBuffer.wrap(header), 0);
            int headerSize = 8;
            if (size == 1) {
                before = out.size();
                in.copy(8, out);
                headerSize = 16;
                size = ByteBuffer.wrap(out.tail(before)).getLong();
            } else if (size == 0) {
                // up to the end of the file; 8 zero bytes in front of mdat are found in real samples
                size = type.equals("\0\0\0\0") ? 8 : in.size() - offset;
            }
            if (size < headerSize) {
                throw new SampleException("bad box size at offset " + offset);
            }
            long length = size - headerSize;
            if (length > in.remaining()) {
                throw new SampleException("truncated: box at offset " + offset + " runs past the end of the file");
            }
            if (type.equals("mdat")) {
                out.markInsertPointBefore(headerSize, "mdat box");
                _mediaBytes = length;
                in.skip(length, null);
                continue;
            }
            switch (type) {
                case "moov", "trak", "mdia", "minf", "stbl" -> {
                    // step into it: the next box read is its first child
                }
                case "moof" -> throw new SampleException("unsupported: fragmented MP4");
                case "stz2" -> throw new SampleException("unsupported: compact sample size box");
                default -> {
                    before = out.size();
                    in.copy(length, out);
                    switch (type) {
                        case "tkhd", "stsz", "stsc", "stco", "co64" ->
                                table(type, ByteBuffer.wrap(out.tail(before)), out, offset);
                        default -> {
                            // kept as it is
                        }
                    }
                }
            }
        }
    }

    private void table(String type, ByteBuffer box, SrsOutput out, long offset) throws SampleException {
        if (type.equals("tkhd")) {
            // version 0: version and flags 4, creation time 4, modification time 4, track ID 4
            if (box.limit() < 16) {
                throw new SampleException("bad tkhd box at offset " + offset);
            }
            if (box.get(0) != 0) {
                throw new SampleException("unsupported: tkhd box version " + box.get(0));
            }
            long id = u32(box, 12);
            if (out.hasTrack(id)) {
                throw new SampleException("track " + id + " appears twice");
            }
            _tables.add(new Tables(out.track(id)));
            return;
        }
        if (_tables.isEmpty()) {
            throw new SampleException(type + " box outside a track at offset " + offset);
        }
        Tables t = _tables.get(_tables.size() - 1);
        // version and flags 4, then for stsz a common sample size 4, then the number of entries 4
        int first = type.equals("stsz") ? 12 : 8;
        if (box.limit() < first) {
            throw new SampleException("bad " + type + " box at offset " + offset);
        }
        int entry = switch (type) {
            case "stsz" -> u32(box, 4) != 0 ? 0 : 4;
            case "stsc" -> 12;
            case "co64" -> 8;
            default -> 4;
        };
        if (u32(box, first - 4) * entry > box.limit() - first) {
            throw new SampleException(type + " box at offset " + offset + " has more entries than bytes");
        }
        boolean twice;
        switch (type) {
            case "stsz" -> {
                twice = t.sizes != null;
                t.sizes = box;
            }
            case "stsc" -> {
                twice = t.chunks != null;
                t.chunks = box;
            }
            default -> {
                twice = t.offsets != null;
                t.offsets = box;
                t.wideOffsets = type.equals("co64");
            }
        }
        if (twice) {
            throw new SampleException("two " + type + " boxes in one track");
        }
    }

    @Override
    public void finish(SampleInput in, SrsOutput out) throws IOException {
        for (Tables t : _tables) {
            if (t.sizes == null || t.chunks == null || t.offsets == null) {
                throw new SampleException("track " + t.track.getNumber() + " has no sample tables");
            }
            t.track.addDataLength(dataLength(t, in.size()));
            signature(t, in);
        }
        if (out.trackBytes() != _mediaBytes) {
            throw new SampleException("the tracks have " + out.trackBytes() + " bytes, the mdat box " + _mediaBytes);
        }
    }

    private static long dataLength(Tables t, long fileSize) throws SampleException {
        long common = u32(t.sizes, 4);
        long count = u32(t.sizes, 8);
        long total = 0;
        if (common != 0) {
            if (count > fileSize / common) {
                throw new SampleException("track " + t.track.getNumber() + " is larger than the file");
            }
            total = common * count;
        } else {
            for (long i = 0; i < count; i++) {
                total += u32(t.sizes, (int) (12 + 4 * i));
            }
        }
        if (total > fileSize) {
            throw new SampleException("track " + t.track.getNumber() + " is larger than the file");
        }
        return total;
    }

    /**
     * Collects the first bytes of a track. A chunk is a run of samples stored together; stsc says how many samples
     * the chunks have, as runs of chunks. Every step uses up a sample, a chunk or signature bytes, so the loops end.
     */
    private static void signature(Tables t, SampleInput in) throws IOException {
        long common = u32(t.sizes, 4);
        long sampleCount = u32(t.sizes, 8);
        long chunkCount = u32(t.offsets, 4);
        long runCount = u32(t.chunks, 4);
        long sample = 0;
        int run = -1;
        for (long chunk = 0; chunk < chunkCount && sample < sampleCount && t.track.missingSignature() > 0; chunk++) {
            while (run + 1 < runCount && u32(t.chunks, 8 + 12 * (run + 1)) <= chunk + 1) {
                run++;
            }
            if (run < 0) {
                throw new SampleException("track " + t.track.getNumber() + " has chunks without samples");
            }
            long inChunk = Math.min(u32(t.chunks, 8 + 12 * run + 4), sampleCount - sample);
            long bytes = 0;
            for (long i = 0; i < inChunk && bytes < t.track.missingSignature(); i++) {
                bytes += common != 0 ? common : u32(t.sizes, (int) (12 + 4 * (sample + i)));
            }
            sample += inChunk;
            int want = (int) Math.min(bytes, t.track.missingSignature());
            if (want > 0) {
                long offset = t.wideOffsets ? t.offsets.getLong((int) (8 + 8 * chunk))
                        : u32(t.offsets, (int) (8 + 4 * chunk));
                t.track.addSignature(in.readAt(offset, want), 0, want);
            }
        }
    }

    private static long u32(ByteBuffer b, int offset) {
        return b.getInt(offset) & 0xffffffffL;
    }

    @Override
    public byte[] blocks(byte[] fileData, Iterable<SampleTrack> tracks) {
        SrsOutput.Bytes all = new SrsOutput.Bytes();
        box(all, "SRSF", fileData);
        for (SampleTrack track : tracks) {
            box(all, "SRST", SrsBlocks.trackData(track));
        }
        return all.toByteArray();
    }

    private static void box(SrsOutput.Bytes out, String type, byte[] data) {
        out.add(ByteBuffer.allocate(4).putInt(8 + data.length).array())
                .add(type.getBytes(StandardCharsets.ISO_8859_1))
                .add(data);
    }
}
