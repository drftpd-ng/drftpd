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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * The two data blocks every SRS file has, from section XII of the SRR format description (srr_spec.txt). All values
 * are little endian, whatever the container uses.
 * <pre>
 * File data:  FLAGS 2, APPLICATION_NAME_SIZE 2, APPLICATION_NAME, FILE_NAME_SIZE 2, FILE_NAME, SAMPLE_SIZE 8, CRC32 4
 * Track data: FLAGS 2, TRACK_NUMBER 2 or 4, TRACK_SIZE 4 or 8, MATCH_OFFSET 8, SIG_SIZE 2, SIGNATURE
 * </pre>
 */
final class SrsBlocks {

    /** 0x1 "simple block fix" and 0x2 "attachments removed", the flags pyReSample sets for every container. */
    static final int FILE_FLAGS = 0x3;
    /** TRACK_NUMBER has 4 bytes. (0x4, an 8 byte TRACK_SIZE, is for samples from 2 GiB, which we refuse.) */
    static final int TRACK_FLAG_BIG_NUMBER = 0x8;

    private static final int MAX_NAME = 1024;

    private SrsBlocks() {
    }

    static byte[] fileData(String appName, String fileName, long size, long crc) throws SampleException {
        byte[] app = appName.getBytes(StandardCharsets.UTF_8);
        byte[] name = fileName.getBytes(StandardCharsets.UTF_8);
        if (app.length > MAX_NAME || name.length > MAX_NAME) {
            throw new SampleException("file name too long");
        }
        return ByteBuffer.allocate(18 + app.length + name.length).order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short) FILE_FLAGS)
                .putShort((short) app.length).put(app)
                .putShort((short) name.length).put(name)
                .putLong(size)
                .putInt((int) crc)
                .array();
    }

    static byte[] trackData(SampleTrack track) {
        boolean big = track.getNumber() > 0xffff;
        byte[] signature = track.getSignature();
        ByteBuffer b = ByteBuffer.allocate(18 + (big ? 2 : 0) + signature.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) (big ? TRACK_FLAG_BIG_NUMBER : 0));
        if (big) {
            b.putInt((int) track.getNumber());
        } else {
            b.putShort((short) track.getNumber());
        }
        // MATCH_OFFSET 0: unknown, we do not have the full video to look the signature up in
        return b.putInt((int) track.getDataLength()).putLong(0).putShort((short) signature.length).put(signature)
                .array();
    }
}
