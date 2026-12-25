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
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * AVI samples, from the RIFF and AVI file format descriptions of Microsoft. The SRS file is the sample without the
 * data of its stream chunks ("00dc", "01wb", ...), and with SRSF and SRST chunks at the start of LIST movi.
 * <p>
 * Lists are stepped into and chunks are walked one after the other: nothing is nested in memory.
 */
final class AviSample implements SampleContainer {

    @Override
    public void walk(SampleInput in, SrsOutput out) throws IOException {
        while (in.remaining() > 0) {
            long offset = in.position();
            int before = out.size();
            in.copy(8, out);
            byte[] header = out.tail(before);
            String id = new String(header, 0, 4, StandardCharsets.ISO_8859_1);
            long length = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(4) & 0xffffffffL;
            if (!isFourCc(id) || offset == 0 && !id.equals("RIFF")) {
                throw new SampleException("bad chunk at offset " + offset);
            }
            if (length > in.remaining()) {
                throw new SampleException("truncated: chunk at offset " + offset + " runs past the end of the file");
            }
            if (id.equals("RIFF") || id.equals("LIST")) {
                if (length < 4) {
                    throw new SampleException("bad list at offset " + offset);
                }
                before = out.size();
                in.copy(4, out);
                String type = new String(out.tail(before), StandardCharsets.ISO_8859_1);
                if (offset == 0 && !type.equals("AVI ")) {
                    throw new SampleException("unsupported: RIFF file that is not an AVI");
                }
                if (id.equals("LIST") && type.equals("movi")) {
                    out.markInsertPoint("movi list");
                }
                continue;
            }
            if (isDigit(id.charAt(0)) && isDigit(id.charAt(1))) {
                SampleTrack track = out.track(Integer.parseInt(id.substring(0, 2)));
                track.addDataLength(length);
                in.skip(length, track);
            } else {
                in.copy(length, out);
            }
            if ((length & 1) == 1) {
                // the padding byte is not always 0, so it is kept
                in.copy(1, out);
            }
        }
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isFourCc(String id) {
        for (int i = 0; i < 4; i++) {
            char c = id.charAt(i);
            if (c != ' ' && !isDigit(c) && !(c >= 'A' && c <= 'Z') && !(c >= 'a' && c <= 'z')) {
                return false;
            }
        }
        return true;
    }

    @Override
    public byte[] blocks(byte[] fileData, Iterable<SampleTrack> tracks) {
        SrsOutput.Bytes all = new SrsOutput.Bytes();
        chunk(all, "SRSF", fileData);
        for (SampleTrack track : tracks) {
            chunk(all, "SRST", SrsBlocks.trackData(track));
        }
        return all.toByteArray();
    }

    private static void chunk(SrsOutput.Bytes out, String id, byte[] data) {
        out.add(id.getBytes(StandardCharsets.ISO_8859_1))
                .add(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(data.length).array())
                .add(data);
        if ((data.length & 1) == 1) {
            out.add(new byte[1]);
        }
    }
}
