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

/**
 * One track of a sample: its number, the size of its data, and its first bytes, which tell where the sample was cut
 * from the full video.
 */
final class SampleTrack {

    /** "256 bytes by default", srr_spec.txt section XII, SIG_SIZE. */
    static final int SIGNATURE_SIZE = 256;

    /**
     * pyReSample makes the signature of a Matroska track longer, in steps of SIGNATURE_SIZE, while it ends in text:
     * the encoder options at the start of a video are the same in many files. When this many steps are still text it
     * is a subtitle track, which gets SIGNATURE_SIZE.
     */
    private static final int TEXT_STEPS = 40;
    private static final int TEXT_LENGTH = 64;
    /** The most data of one block that {@link #addBlockSignature} looks at. */
    static final int MAX_BLOCK_SIGNATURE = (TEXT_STEPS - 1) * SIGNATURE_SIZE;

    private final long _number;
    private long _dataLength;
    private final ByteArrayOutputStream _signature = new ByteArrayOutputStream(SIGNATURE_SIZE);

    SampleTrack(long number) {
        _number = number;
    }

    long getNumber() {
        return _number;
    }

    long getDataLength() {
        return _dataLength;
    }

    void addDataLength(long length) {
        _dataLength += length;
    }

    int missingSignature() {
        return Math.max(0, SIGNATURE_SIZE - _signature.size());
    }

    /**
     * Adds the start of a Matroska block, of a length chosen like pyReSample does.
     *
     * @param head       the first bytes of the data of the block, up to {@link #MAX_BLOCK_SIGNATURE}
     * @param dataLength length of all the data of the block
     */
    void addBlockSignature(byte[] head, long dataLength) {
        if (missingSignature() > 0) {
            _signature.write(head, 0, Math.min(head.length, blockSignatureLength(head, dataLength, _signature.size())));
        }
    }

    static int blockSignatureLength(byte[] head, long dataLength, int already) {
        for (int step = 1; step < TEXT_STEPS; step++) {
            int end = SIGNATURE_SIZE * step - already;
            long from = end - TEXT_LENGTH;
            if (from < 0) {
                // as pyReSample: a negative start counts from the end of the block
                from = Math.max(0, dataLength + from);
            }
            if (!isText(head, from, end)) {
                return end;
            }
        }
        return SIGNATURE_SIZE - already;
    }

    /** Nothing at all counts as text: a short block does not end the search. */
    private static boolean isText(byte[] data, long from, int to) {
        for (long i = from; i < Math.min(to, data.length); i++) {
            if (data[(int) i] < 0) {
                return false;
            }
        }
        return true;
    }

    void addSignature(byte[] data, int offset, int length) {
        _signature.write(data, offset, Math.min(length, missingSignature()));
    }

    byte[] getSignature() {
        return _signature.toByteArray();
    }
}
