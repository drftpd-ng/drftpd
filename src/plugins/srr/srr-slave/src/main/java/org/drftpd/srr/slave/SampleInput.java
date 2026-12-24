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
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.zip.CRC32;

/**
 * Reads a sample once, from start to end, through one small buffer, and computes the CRC32 of the whole file on the
 * way. Reading is slowed down to a fixed rate so that transfers keep the disk, and ends with a
 * {@link SampleException} when it takes too long. The file is closed while waiting, see {@link SampleFile}.
 */
final class SampleInput {

    interface Sleeper {
        void sleep(long nanos) throws InterruptedException;
    }

    /** 16 reads per second at the normal rate: each one opens the file. */
    private static final int BUFFER_SIZE = 1024 * 1024;

    private final SampleFile _file;
    private final long _size;
    private final long _bytesPerSecond;
    private final LongSupplier _clock;
    private final Sleeper _sleeper;
    private final long _start;
    private final long _timeoutNanos;
    private final ByteBuffer _buffer;
    private final CRC32 _crc = new CRC32();
    /** Bytes read from the file into the buffer so far. */
    private long _loaded;

    SampleInput(SampleFile file) {
        this(file, SrrProtocol.SAMPLE_BYTES_PER_SECOND, TimeUnit.SECONDS.toNanos(SrrProtocol.SAMPLE_TIMEOUT_SECONDS),
                System::nanoTime, TimeUnit.NANOSECONDS::sleep);
    }

    SampleInput(SampleFile file, long bytesPerSecond, long timeoutNanos, LongSupplier clock, Sleeper sleeper) {
        _file = file;
        _size = file.size();
        _buffer = ByteBuffer.allocate((int) Math.min(BUFFER_SIZE, _size)).flip();
        _bytesPerSecond = bytesPerSecond;
        _timeoutNanos = timeoutNanos;
        _clock = clock;
        _sleeper = sleeper;
        _start = clock.getAsLong();
    }

    long size() {
        return _size;
    }

    long position() {
        return _loaded - _buffer.remaining();
    }

    long remaining() {
        return _size - position();
    }

    int read() throws IOException {
        if (!_buffer.hasRemaining()) {
            fill();
        }
        return _buffer.get() & 0xff;
    }

    /** Copies bytes to the output, which has the limit on what is kept in memory. */
    void copy(long length, SrsOutput out) throws IOException {
        checkLength(length);
        out.checkRoom(length);
        long left = length;
        while (left > 0) {
            if (!_buffer.hasRemaining()) {
                fill();
            }
            int n = (int) Math.min(left, _buffer.remaining());
            out.write(_buffer.array(), _buffer.position(), n);
            _buffer.position(_buffer.position() + n);
            left -= n;
        }
    }

    /** Reads past track data, giving its first bytes to the track as signature (track may be null). */
    void skip(long length, SampleTrack track) throws IOException {
        checkLength(length);
        long left = length;
        while (left > 0) {
            if (!_buffer.hasRemaining()) {
                fill();
            }
            int n = (int) Math.min(left, _buffer.remaining());
            if (track != null) {
                track.addSignature(_buffer.array(), _buffer.position(), n);
            }
            _buffer.position(_buffer.position() + n);
            left -= n;
        }
    }

    /** Reads some track data into memory. The caller bounds the length. */
    byte[] take(int length) throws IOException {
        checkLength(length);
        byte[] data = new byte[length];
        int done = 0;
        while (done < length) {
            if (!_buffer.hasRemaining()) {
                fill();
            }
            int n = Math.min(length - done, _buffer.remaining());
            _buffer.get(data, done, n);
            done += n;
        }
        return data;
    }

    /** Reads a few bytes anywhere in the file. Only valid after {@link #finish()}. */
    byte[] readAt(long offset, int length) throws IOException {
        if (offset < 0 || length < 0 || length > BUFFER_SIZE || offset > _size - length) {
            throw new SampleException("track data outside the file");
        }
        checkTime();
        ByteBuffer data = ByteBuffer.allocate(length);
        _file.read(offset, data);
        return data.array();
    }

    /**
     * Checks that the whole file was read and did not change meanwhile.
     *
     * @return the CRC32 of the file
     */
    long finish() throws IOException {
        if (remaining() != 0) {
            throw new SampleException(remaining() + " bytes left after the last element");
        }
        _file.checkUnchanged();
        return _crc.getValue();
    }

    private void checkLength(long length) throws SampleException {
        if (length < 0 || length > remaining()) {
            throw new SampleException("truncated: element at offset " + position() + " runs past the end of the file");
        }
    }

    private void fill() throws IOException {
        if (_loaded >= _size) {
            throw new SampleException("truncated: unexpected end of file");
        }
        throttle();
        _buffer.clear();
        _buffer.limit((int) Math.min(BUFFER_SIZE, _size - _loaded));
        try {
            _file.read(_loaded, _buffer);
        } finally {
            _buffer.flip();
        }
        _crc.update(_buffer.array(), 0, _buffer.limit());
        _loaded += _buffer.limit();
        checkTime();
    }

    private void throttle() throws IOException {
        long due = (long) (_loaded * 1e9 / _bytesPerSecond);
        long ahead = due - (_clock.getAsLong() - _start);
        if (ahead > 0) {
            try {
                _sleeper.sleep(ahead);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted while reading a sample");
            }
        }
        checkTime();
    }

    private void checkTime() throws SampleException {
        if (_clock.getAsLong() - _start > _timeoutNanos) {
            throw new SampleException("reading took too long, gave up at offset " + position());
        }
    }
}
