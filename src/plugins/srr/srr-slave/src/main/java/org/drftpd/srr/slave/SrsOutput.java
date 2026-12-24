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
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The SRS file being built: the container structure copied from the sample, the place where the SRS blocks go, and
 * the tracks seen so far. Refuses to grow above its limit, which also bounds the number of elements a crafted sample
 * can make us walk, because every element copies at least its header here.
 */
final class SrsOutput {

    /** A byte buffer whose end can be read without copying all of it. */
    static final class Bytes extends ByteArrayOutputStream {

        Bytes add(byte[] data) {
            write(data, 0, data.length);
            return this;
        }

        byte[] tail(int from) {
            return Arrays.copyOfRange(buf, from, count);
        }
    }

    private final int _maxBytes;
    private final int _maxTracks;
    private final Bytes _out = new Bytes();
    private final Map<Long, SampleTrack> _tracks = new LinkedHashMap<>();
    private int _insertAt = -1;

    SrsOutput(int maxBytes, int maxTracks) {
        _maxBytes = maxBytes;
        _maxTracks = maxTracks;
    }

    void checkRoom(long more) throws SampleException {
        if (more > _maxBytes - _out.size()) {
            throw new SampleException("more than " + _maxBytes + " bytes of container data");
        }
    }

    void write(byte[] data, int offset, int length) throws SampleException {
        checkRoom(length);
        _out.write(data, offset, length);
    }

    void write(int b) throws SampleException {
        checkRoom(1);
        _out.write(b);
    }

    int size() {
        return _out.size();
    }

    /** @return a copy of what was written after the given size */
    byte[] tail(int size) {
        return _out.tail(size);
    }

    /** Like {@link #markInsertPoint}, but in front of the last bytes written. */
    void markInsertPointBefore(int bytes, String what) throws SampleException {
        markInsertPoint(what);
        _insertAt -= bytes;
    }

    /** The SRS blocks go here. A sample with two such places is not supported. */
    void markInsertPoint(String what) throws SampleException {
        if (_insertAt >= 0) {
            throw new SampleException("unsupported: more than one " + what);
        }
        _insertAt = _out.size();
    }

    boolean hasInsertPoint() {
        return _insertAt >= 0;
    }

    SampleTrack track(long number) throws SampleException {
        SampleTrack track = _tracks.get(number);
        if (track == null) {
            if (number < 0 || number > 0xffffffffL) {
                throw new SampleException("track number out of range");
            }
            if (_tracks.size() >= _maxTracks) {
                throw new SampleException("more than " + _maxTracks + " tracks");
            }
            track = new SampleTrack(number);
            _tracks.put(number, track);
        }
        return track;
    }

    boolean hasTrack(long number) {
        return _tracks.containsKey(number);
    }

    Iterable<SampleTrack> tracks() {
        return _tracks.values();
    }

    long trackBytes() {
        long total = 0;
        for (SampleTrack track : _tracks.values()) {
            total += track.getDataLength();
        }
        return total;
    }

    /** @return the SRS file: the structure with the given blocks at the insert point */
    byte[] assemble(byte[] blocks) throws IOException {
        checkRoom(blocks.length);
        byte[] structure = _out.toByteArray();
        ByteArrayOutputStream all = new ByteArrayOutputStream(structure.length + blocks.length);
        all.write(structure, 0, _insertAt);
        all.write(blocks);
        all.write(structure, _insertAt, structure.length - _insertAt);
        return all.toByteArray();
    }
}
