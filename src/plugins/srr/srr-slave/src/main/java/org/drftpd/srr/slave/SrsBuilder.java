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

import org.drftpd.srr.common.SrrProtocol;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;

/**
 * Builds the content of an SRS (ReSample) file from a video sample: the structure of the container without the video
 * and audio data, plus size, CRC32 and the first bytes of every track. With it and the full video, pyReSample can
 * rebuild the sample.
 * <p>
 * Written from the container specifications and section XII of the SRR format description. That section leaves open
 * where the SRS blocks go in each container and which elements lose their data; both follow pyReSample (MIT licence,
 * https://github.com/srrDB/pyrescene). No code was copied from it.
 * <p>
 * Samples are uploaded by users: every size is checked against the file before use, and memory, tracks and time are
 * limited ({@link SrrProtocol}). Anything unexpected ends in a {@link SampleException}.
 */
final class SrsBuilder {

    static final String APP_NAME = "DrFTPD";
    private static final int MIN_SIZE = 14;

    private SrsBuilder() {
    }

    static byte[] build(SeekableByteChannel channel, String fileName, long maxBytes) throws IOException {
        long size = channel.size();
        if (size > Math.min(maxBytes, SrrProtocol.MAX_SAMPLE_BYTES)) {
            throw new SampleException("too large, " + size + " bytes");
        }
        SampleContainer container = detect(channel, size);
        return build(container, new SampleInput(channel), fileName, SrrProtocol.MAX_SRS_BYTES);
    }

    static byte[] build(SampleContainer container, SampleInput in, String fileName, int maxSrsBytes)
            throws IOException {
        SrsOutput out = new SrsOutput(maxSrsBytes, SrrProtocol.MAX_SAMPLE_TRACKS);
        container.walk(in, out);
        long crc = in.finish();
        if (!out.hasInsertPoint()) {
            throw new SampleException("no media data");
        }
        container.finish(in, out);
        if (out.trackBytes() == 0) {
            throw new SampleException("no track data");
        }
        byte[] fileData = SrsBlocks.fileData(APP_NAME, fileName, in.size(), crc);
        return out.assemble(container.blocks(fileData, out.tracks()));
    }

    /** The format follows from the content, not from the file name. */
    static SampleContainer detect(SeekableByteChannel channel, long size) throws IOException {
        if (size < MIN_SIZE) {
            throw new SampleException("too small, " + size + " bytes");
        }
        ByteBuffer start = ByteBuffer.allocate(8);
        channel.position(0);
        while (start.hasRemaining()) {
            if (channel.read(start) < 0) {
                throw new SampleException("the file changed while reading");
            }
        }
        if (start.getInt(0) == MkvSample.ID_EBML) {
            return new MkvSample();
        }
        String text = new String(start.array(), StandardCharsets.ISO_8859_1);
        if (text.startsWith("RIFF")) {
            return new AviSample();
        }
        if (text.startsWith("ftyp", 4)) {
            return new Mp4Sample();
        }
        throw new SampleException("unsupported: not a MKV, MP4 or AVI file");
    }
}
