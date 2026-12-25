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
 * {@link SampleException} when it takes too long.
 * <p>
 * The file is closed between two reads, see {@link SampleFile}, also when the disk is so busy that reading is slower than
 * the fixed rate: then it stays closed as long as it was open, and at least for {@link #MIN_CLOSED_NANOS}. A rename on
 * the slave, which is tried again every 20 ms for a second, always finds such a moment.
 */
final class SampleInput {

    interface Sleeper {
        void sleep(long nanos) throws InterruptedException;
    }

    /** Largest read. 16 per second at the normal rate, each one opens the file. */
    private static final int BUFFER_SIZE = 1024 * 1024;
    /** Smallest read. Reads grow and shrink with the speed of the disk so that none has the file open for long. */
    private static final int MIN_READ_SIZE = 64 * 1024;
    private static final long FAST_READ_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final long SLOW_READ_NANOS = TimeUnit.MILLISECONDS.toNanos(200);

    static final long MIN_CLOSED_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    /** Reads that follow each other without a break may have the file open this long in total. */
    private static final long MAX_OPEN_NANOS = TimeUnit.MILLISECONDS.toNanos(10);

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
    private int _readSize = 4 * MIN_READ_SIZE;
    /** How long the file was open since the last break, and when it was closed. */
    private long _open;
    private long _closedAt;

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
        read(offset, data, 0);
        checkTime();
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
        _buffer.clear();
        _buffer.limit((int) Math.min(_readSize, _size - _loaded));
        long took;
        try {
            took = read(_loaded, _buffer, (long) (_loaded * 1e9 / _bytesPerSecond));
        } finally {
            _buffer.flip();
        }
        if (took > SLOW_READ_NANOS) {
            _readSize = Math.max(MIN_READ_SIZE, _readSize / 2);
        } else if (took < FAST_READ_NANOS) {
            _readSize = Math.min(BUFFER_SIZE, _readSize * 2);
        }
        _crc.update(_buffer.array(), 0, _buffer.limit());
        _loaded += _buffer.limit();
        checkTime();
    }

    /**
     * Waits as long as the file has to stay closed, then opens it for one read.
     *
     * @param due when the fixed rate allows this read, in nanoseconds from the start
     * @return how long the file was open
     */
    private long read(long offset, ByteBuffer buffer, long due) throws IOException {
        long now = _clock.getAsLong();
        long closed = now - _closedAt;
        long pause = Math.max(MIN_CLOSED_NANOS, _open);
        long wait = Math.max(due - (now - _start), _open > MAX_OPEN_NANOS ? pause - closed : 0);
        if (wait > 0) {
            try {
                _sleeper.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted while reading a sample");
            }
        }
        checkTime();
        long opened = _clock.getAsLong();
        if (opened - _closedAt >= pause) {
            _open = 0;
        }
        _file.read(offset, buffer);
        _closedAt = _clock.getAsLong();
        _open += _closedAt - opened;
        return _closedAt - opened;
    }

    private void checkTime() throws SampleException {
        if (_clock.getAsLong() - _start > _timeoutNanos) {
            throw new SampleException("reading took too long, gave up at offset " + position());
        }
    }
}
