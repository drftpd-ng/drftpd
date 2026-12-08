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
package org.drftpd.master.network;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.Reader;
import java.util.Properties;

/**
 * Reads command lines from the control connection with a maximum line length.
 * <p>
 * Line endings are handled like {@link java.io.BufferedReader#readLine()}: a line ends with
 * {@code \n}, {@code \r\n} or a lone {@code \r}. At the end of the stream a pending partial line
 * is returned, and {@code null} once nothing is left.
 * <p>
 * The control socket has a read timeout so the connection can check for idle sessions. When the
 * underlying reader throws an {@link InterruptedIOException} (such as a
 * {@link java.net.SocketTimeoutException}) the chars read so far stay in this reader, and the next
 * call to {@link #readLine()} continues the same line. {@code BufferedReader.readLine()} drops them.
 * <p>
 * Not thread safe: only the connection thread reads from it.
 */
public class ControlLineReader {

    private static final Logger logger = LogManager.getLogger(ControlLineReader.class);

    public static final String MAX_LENGTH_PROPERTY = "control.line.max";

    public static final int DEFAULT_MAX_LENGTH = 65536;

    public static final int MIN_MAX_LENGTH = 512;

    public static final int MAX_MAX_LENGTH = 1048576;

    // a builder that grew past this many chars is replaced instead of reused
    static final int KEEP_CAPACITY = 8192;

    private final Reader _in;

    private final int _maxLength;

    private StringBuilder _line = new StringBuilder();

    // true when the previous line ended with \r, so a following \n belongs to it
    private boolean _skipLF = false;

    public ControlLineReader(Reader in, int maxLength) {
        if (maxLength < 1) {
            throw new IllegalArgumentException("maxLength must be at least 1, got " + maxLength);
        }
        _in = in;
        _maxLength = maxLength;
    }

    public int getMaxLength() {
        return _maxLength;
    }

    /**
     * @return the next line without its line ending, or {@code null} at the end of the stream
     * @throws LineTooLongException  if the line has more than {@link #getMaxLength()} chars
     * @throws InterruptedIOException if the underlying read times out; the partial line is kept
     * @throws IOException           on other read errors
     */
    public String readLine() throws IOException {
        while (true) {
            int c = _in.read();
            if (c == -1) {
                _skipLF = false;
                if (_line.length() == 0) {
                    return null;
                }
                return takeLine();
            }
            if (_skipLF) {
                _skipLF = false;
                if (c == '\n') {
                    continue;
                }
            }
            if (c == '\n') {
                return takeLine();
            }
            if (c == '\r') {
                _skipLF = true;
                return takeLine();
            }
            if (_line.length() >= _maxLength) {
                resetLine();
                throw new LineTooLongException(_maxLength);
            }
            _line.append((char) c);
        }
    }

    private String takeLine() {
        String line = _line.toString();
        resetLine();
        return line;
    }

    private void resetLine() {
        if (_line.length() > KEEP_CAPACITY) {
            _line = new StringBuilder();
        } else {
            _line.setLength(0);
        }
    }

    // package private for tests
    int lineCapacity() {
        return _line.capacity();
    }

    /**
     * Reads {@value #MAX_LENGTH_PROPERTY} from the given properties.
     *
     * @return the configured value limited to {@link #MIN_MAX_LENGTH}..{@link #MAX_MAX_LENGTH}
     * (a value outside that range logs a warning), or {@link #DEFAULT_MAX_LENGTH} when it is
     * missing, or empty, not a number or not positive (the latter three log a warning)
     */
    public static int parseMaxLength(Properties props) {
        String value = props == null ? null : props.getProperty(MAX_LENGTH_PROPERTY);
        if (value == null) {
            return DEFAULT_MAX_LENGTH;
        }
        value = value.trim();
        try {
            int max = Integer.parseInt(value);
            if (max >= 1) {
                if (max < MIN_MAX_LENGTH || max > MAX_MAX_LENGTH) {
                    int clamped = max < MIN_MAX_LENGTH ? MIN_MAX_LENGTH : MAX_MAX_LENGTH;
                    logger.warn("Value [{}] for '{}' is outside {}..{}, using [{}]",
                            value, MAX_LENGTH_PROPERTY, MIN_MAX_LENGTH, MAX_MAX_LENGTH, clamped);
                    return clamped;
                }
                return max;
            }
        } catch (NumberFormatException e) {
            // handled below
        }
        logger.warn("Invalid value [{}] for '{}', it must be a positive integer, using the default [{}]",
                value, MAX_LENGTH_PROPERTY, DEFAULT_MAX_LENGTH);
        return DEFAULT_MAX_LENGTH;
    }

    /**
     * Thrown when a line is longer than the maximum length.
     */
    public static class LineTooLongException extends IOException {
        public LineTooLongException(int maxLength) {
            super("Command line longer than " + maxLength + " chars");
        }
    }
}
