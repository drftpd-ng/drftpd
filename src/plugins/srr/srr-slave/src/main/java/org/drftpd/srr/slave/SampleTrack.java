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
        return SIGNATURE_SIZE - _signature.size();
    }

    void addSignature(byte[] data, int offset, int length) {
        _signature.write(data, offset, Math.min(length, missingSignature()));
    }

    byte[] getSignature() {
        return _signature.toByteArray();
    }
}
