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

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringReader;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

public class ControlLineReaderTest {

    private static final String TIMEOUT = "\u0000TIMEOUT\u0000";

    /**
     * Serves the given chunks one per read call, like data arriving on a socket.
     * The {@link #TIMEOUT} chunk throws a SocketTimeoutException, like a socket with SO_TIMEOUT.
     */
    private static class ChunkedReader extends Reader {
        private final Deque<String> _chunks;

        ChunkedReader(String... chunks) {
            _chunks = new ArrayDeque<>(Arrays.asList(chunks));
        }

        @Override
        public int read(char[] buf, int off, int len) throws IOException {
            String chunk = _chunks.poll();
            if (chunk == null) {
                return -1;
            }
            if (chunk == TIMEOUT) {
                throw new SocketTimeoutException("Read timed out");
            }
            int n = Math.min(len, chunk.length());
            chunk.getChars(0, n, buf, off);
            if (n < chunk.length()) {
                _chunks.addFirst(chunk.substring(n));
            }
            return n;
        }

        @Override
        public void close() {
        }
    }

    /** Wraps the source like BaseFtpConnection does: a BufferedReader over the socket reader. */
    private static ControlLineReader reader(Reader source, int max) {
        return new ControlLineReader(new BufferedReader(source), max);
    }

    private static ControlLineReader reader(String data, int max) {
        return reader(new StringReader(data), max);
    }

    private static String repeat(char c, int n) {
        char[] chars = new char[n];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    /** Calls readLine until it returns a line, counting the timeouts on the way. */
    private static String readThroughTimeouts(ControlLineReader r, int[] timeouts) throws IOException {
        while (true) {
            try {
                return r.readLine();
            } catch (SocketTimeoutException e) {
                timeouts[0]++;
            }
        }
    }

    @Test
    public void lineEndingsMatchBufferedReader() throws IOException {
        String data = "USER a\nPASS b\r\nPWD\rCWD /x\r\rLIST\n\nNOOP";
        ControlLineReader r = reader(data, 100);
        BufferedReader expected = new BufferedReader(new StringReader(data));
        String line;
        do {
            line = expected.readLine();
            assertEquals(line, r.readLine());
        } while (line != null);
    }

    @Test
    public void eachLineEnding() throws IOException {
        assertEquals("USER a", reader("USER a\n", 100).readLine());
        assertEquals("USER a", reader("USER a\r\n", 100).readLine());
        assertEquals("USER a", reader("USER a\r", 100).readLine());

        ControlLineReader r = reader("A\r\nB\rC\nD\r\n", 100);
        assertEquals("A", r.readLine());
        assertEquals("B", r.readLine());
        assertEquals("C", r.readLine());
        assertEquals("D", r.readLine());
        assertNull(r.readLine());
    }

    @Test
    public void emptyLinesAreReturned() throws IOException {
        ControlLineReader r = reader("\r\n\nA\r\n", 100);
        assertEquals("", r.readLine());
        assertEquals("", r.readLine());
        assertEquals("A", r.readLine());
        assertNull(r.readLine());
    }

    @Test
    public void crAndLfSplitByTimeoutIsOneLineEnding() throws IOException {
        ControlLineReader r = reader(new ChunkedReader("USER a\r", TIMEOUT, "\nPASS b\r\n"), 100);
        int[] timeouts = {0};
        assertEquals("USER a", readThroughTimeouts(r, timeouts));
        assertEquals("PASS b", readThroughTimeouts(r, timeouts));
        assertEquals(1, timeouts[0]);
        assertNull(r.readLine());
    }

    @Test
    public void eofReturnsNull() throws IOException {
        assertNull(reader("", 100).readLine());
    }

    @Test
    public void eofInTheMiddleOfALine() throws IOException {
        // Same as BufferedReader: the partial line is returned, then null.
        ControlLineReader r = reader("USER a\r\nPAS", 100);
        assertEquals("USER a", r.readLine());
        assertEquals("PAS", r.readLine());
        assertNull(r.readLine());
    }

    @Test
    public void eofAfterTimeoutInTheMiddleOfALine() throws IOException {
        ControlLineReader r = reader(new ChunkedReader("PA", TIMEOUT, "SS"), 100);
        assertThrows(SocketTimeoutException.class, r::readLine);
        assertEquals("PASS", r.readLine());
        assertNull(r.readLine());
    }

    @Test
    public void lineAtTheLimitIsAccepted() throws IOException {
        String line = repeat('a', 64);
        assertEquals(line, reader(line + "\r\n", 64).readLine());
        assertEquals(line, reader(line + "\n", 64).readLine());
        assertEquals(line, reader(line + "\r", 64).readLine());
        assertEquals(line, reader(line, 64).readLine());
    }

    @Test
    public void lineOverTheLimitIsRefused() {
        String line = repeat('a', 65);
        assertThrows(ControlLineReader.LineTooLongException.class, () -> reader(line + "\r\n", 64).readLine());
        assertThrows(ControlLineReader.LineTooLongException.class, () -> reader(line, 64).readLine());
    }

    @Test
    public void defaultLimitAcceptsLongPaths() throws IOException {
        String line = "CWD /" + repeat('d', 7600);
        assertEquals(line, reader(line + "\r\n", ControlLineReader.DEFAULT_MAX_LENGTH).readLine());
    }

    @Test
    public void overLimitStopsReadingAtTheLimit() throws IOException {
        // The reader must not consume (and buffer) more than limit + 1 chars of the long line.
        String data = repeat('a', 1000) + "\r\n";
        int[] consumed = {0};
        Reader counting = new Reader() {
            private final StringReader _in = new StringReader(data);

            @Override
            public int read(char[] buf, int off, int len) throws IOException {
                int n = _in.read(buf, off, len);
                if (n > 0) {
                    consumed[0] += n;
                }
                return n;
            }

            @Override
            public int read() throws IOException {
                int c = _in.read();
                if (c != -1) {
                    consumed[0]++;
                }
                return c;
            }

            @Override
            public void close() {
            }
        };
        ControlLineReader r = new ControlLineReader(counting, 10);
        assertThrows(ControlLineReader.LineTooLongException.class, r::readLine);
        assertEquals(11, consumed[0]);
    }

    @Test
    public void slowLineIsAssembledAcrossTimeouts() throws IOException {
        ControlLineReader r = reader(new ChunkedReader(
                "CW", TIMEOUT, "D /some", TIMEOUT, TIMEOUT, "/dir", TIMEOUT, "\r", TIMEOUT, "\nNOOP\r\n"), 100);
        int[] timeouts = {0};
        assertEquals("CWD /some/dir", readThroughTimeouts(r, timeouts));
        assertEquals("NOOP", readThroughTimeouts(r, timeouts));
        assertEquals(5, timeouts[0]);
        assertNull(r.readLine());
    }

    @Test
    public void slowLongLineIsRefusedOncePastTheLimit() throws IOException {
        String chunk = repeat('a', 30);
        ControlLineReader r = reader(new ChunkedReader(
                chunk, TIMEOUT, chunk, TIMEOUT, chunk, TIMEOUT, chunk, TIMEOUT, "\r\n"), 100);
        int timeouts = 0;
        while (true) {
            try {
                r.readLine();
                fail("a 120 char line must not be returned with a limit of 100");
            } catch (SocketTimeoutException e) {
                timeouts++;
            } catch (ControlLineReader.LineTooLongException e) {
                break;
            }
        }
        // 90 chars after three chunks, the fourth chunk passes the limit
        assertEquals(3, timeouts);
    }

    @Test
    public void slowLineAtTheLimitIsAccepted() throws IOException {
        String chunk = repeat('a', 25);
        ControlLineReader r = reader(new ChunkedReader(
                chunk, TIMEOUT, chunk, TIMEOUT, chunk, TIMEOUT, chunk, TIMEOUT, "\r\n"), 100);
        int[] timeouts = {0};
        assertEquals(repeat('a', 100), readThroughTimeouts(r, timeouts));
        assertEquals(4, timeouts[0]);
    }

    /**
     * The previous code read with BufferedReader.readLine(), which has no limit and drops the
     * chars of a partial line when the socket read times out. This pins that behaviour of the JDK
     * class, which is why ControlLineReader keeps the partial line itself.
     */
    @Test
    public void bufferedReaderDropsPartialLineOnTimeout() throws IOException {
        BufferedReader br = new BufferedReader(new ChunkedReader("CW", TIMEOUT, "D /dir\r\n"));
        assertThrows(SocketTimeoutException.class, br::readLine);
        assertEquals("D /dir", br.readLine());

        ControlLineReader r = reader(new ChunkedReader("CW", TIMEOUT, "D /dir\r\n"), 100);
        assertThrows(SocketTimeoutException.class, r::readLine);
        assertEquals("CWD /dir", r.readLine());
    }

    @Test
    public void bufferedReaderHasNoLimit() throws IOException {
        String line = repeat('a', ControlLineReader.DEFAULT_MAX_LENGTH + 1);
        assertEquals(line, new BufferedReader(new StringReader(line + "\r\n")).readLine());
        assertThrows(ControlLineReader.LineTooLongException.class,
                () -> reader(line + "\r\n", ControlLineReader.DEFAULT_MAX_LENGTH).readLine());
    }

    @Test
    public void iso88591CharsAreKept() throws IOException {
        byte[] bytes = "CWD /café\r\n".getBytes(StandardCharsets.ISO_8859_1);
        ControlLineReader r = new ControlLineReader(new BufferedReader(new InputStreamReader(
                new ByteArrayInputStream(bytes), StandardCharsets.ISO_8859_1)), 100);
        assertEquals("CWD /café", r.readLine());
    }

    @Test
    public void invalidMaxLengthIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new ControlLineReader(new StringReader(""), 0));
    }

    @Test
    public void parseMaxLengthDefault() {
        assertEquals(65536, ControlLineReader.DEFAULT_MAX_LENGTH);
        assertEquals(ControlLineReader.DEFAULT_MAX_LENGTH, ControlLineReader.parseMaxLength(new Properties()));
        assertEquals(ControlLineReader.DEFAULT_MAX_LENGTH, ControlLineReader.parseMaxLength(null));
    }

    @Test
    public void parseMaxLengthValid() {
        Properties p = new Properties();
        p.setProperty("control.line.max", "8192");
        assertEquals(8192, ControlLineReader.parseMaxLength(p));
        p.setProperty("control.line.max", " 1024 ");
        assertEquals(1024, ControlLineReader.parseMaxLength(p));
        p.setProperty("control.line.max", "512");
        assertEquals(512, ControlLineReader.parseMaxLength(p));
        p.setProperty("control.line.max", "1048576");
        assertEquals(1048576, ControlLineReader.parseMaxLength(p));
    }

    @Test
    public void parseMaxLengthIsClamped() {
        Properties p = new Properties();
        p.setProperty("control.line.max", "1");
        assertEquals(512, ControlLineReader.parseMaxLength(p));
        p.setProperty("control.line.max", "511");
        assertEquals(512, ControlLineReader.parseMaxLength(p));
        p.setProperty("control.line.max", "1048577");
        assertEquals(1048576, ControlLineReader.parseMaxLength(p));
        p.setProperty("control.line.max", "2000000000");
        assertEquals(1048576, ControlLineReader.parseMaxLength(p));
    }

    @Test
    public void largeLineDoesNotKeepItsCapacity() throws IOException {
        int len = 50000;
        String big = "A".repeat(len);
        ControlLineReader r = new ControlLineReader(new StringReader(big + "\nNOOP\n"), 65536);
        assertEquals(big, r.readLine());
        assertTrue(r.lineCapacity() < 8192, "capacity " + r.lineCapacity());
        assertEquals("NOOP", r.readLine());
    }

    @Test
    public void refusedLineDoesNotKeepItsCapacity() {
        ControlLineReader r = new ControlLineReader(new StringReader("B".repeat(20000) + "\n"), 10000);
        assertThrows(ControlLineReader.LineTooLongException.class, r::readLine);
        assertTrue(r.lineCapacity() < 8192, "capacity " + r.lineCapacity());
    }

    @Test
    public void parseMaxLengthInvalidFallsBackToDefault() {
        for (String value : new String[]{"", "abc", "0", "-5", "1.5", "99999999999"}) {
            Properties p = new Properties();
            p.setProperty("control.line.max", value);
            assertEquals(ControlLineReader.DEFAULT_MAX_LENGTH, ControlLineReader.parseMaxLength(p), value);
        }
    }
}
