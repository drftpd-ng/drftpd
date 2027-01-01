/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.common.io;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** ASCII transfers: each line end goes out as CR LF */
public class AddAsciiOutputStreamTest {

    /** Counts flush() and close(), to see what is passed on */
    private static class Target extends ByteArrayOutputStream {
        private int _flushed;
        private int _closed;

        @Override
        public void flush() {
            _flushed++;
        }

        @Override
        public void close() {
            _closed++;
        }
    }

    private static void check(String in, String expected) throws IOException {
        byte[] bytes = in.getBytes(StandardCharsets.ISO_8859_1);
        Target single = new Target();
        AddAsciiOutputStream out = new AddAsciiOutputStream(single);
        for (byte b : bytes) {
            out.write(b);
        }
        assertEquals(expected, single.toString(StandardCharsets.ISO_8859_1));

        Target whole = new Target();
        new AddAsciiOutputStream(whole).write(bytes);
        assertEquals(expected, whole.toString(StandardCharsets.ISO_8859_1));
    }

    @Test
    public void testLineEnds() throws IOException {
        check("", "");
        check("no line end", "no line end");
        check("a\nb\n", "a\r\nb\r\n");
        check("\n\n", "\r\n\r\n");
        check("a\r\nb\r\n", "a\r\nb\r\n");
        check("a\rb", "a\rb");
        check("\r\r\n", "\r\r\n");
        check("\r\n\n", "\r\n\r\n");
    }

    @Test
    public void testOtherBytesStayAsTheyAre() throws IOException {
        check("\u0000\u007f\u0080\u008a\u00ff", "\u0000\u007f\u0080\u008a\u00ff");
    }

    @Test
    public void testCarriageReturnIsRememberedBetweenCalls() throws IOException {
        Target target = new Target();
        AddAsciiOutputStream out = new AddAsciiOutputStream(target);
        out.write("a\r".getBytes(StandardCharsets.US_ASCII));
        out.write("\nb".getBytes(StandardCharsets.US_ASCII));
        out.write('\r');
        out.write(new byte[0]);
        out.write("\n".getBytes(StandardCharsets.US_ASCII));
        out.write('\n');
        assertEquals("a\r\nb\r\n\r\n", target.toString(StandardCharsets.US_ASCII));
    }

    @Test
    public void testPartOfAnArray() throws IOException {
        Target target = new Target();
        AddAsciiOutputStream out = new AddAsciiOutputStream(target);
        out.write("xx\ny\nzz".getBytes(StandardCharsets.US_ASCII), 2, 3);
        assertEquals("\r\ny\r\n", target.toString(StandardCharsets.US_ASCII));
        assertThrows(IndexOutOfBoundsException.class, () -> out.write(new byte[3], 2, 2));
    }

    /** Blocks of any size give the same bytes as one byte at a time */
    @Test
    public void testBlocksGiveTheSameAsSingleBytes() throws IOException {
        Random random = new Random(42);
        for (int round = 0; round < 500; round++) {
            byte[] data = new byte[random.nextInt(60)];
            for (int i = 0; i < data.length; i++) {
                data[i] = (byte) "\r\nab".charAt(random.nextInt(4));
            }
            Target single = new Target();
            AddAsciiOutputStream bytewise = new AddAsciiOutputStream(single);
            for (byte b : data) {
                bytewise.write(b);
            }
            Target blocks = new Target();
            AddAsciiOutputStream blockwise = new AddAsciiOutputStream(blocks);
            int at = 0;
            while (at < data.length) {
                int length = Math.min(random.nextInt(8), data.length - at);
                blockwise.write(data, at, length);
                at += length;
            }
            assertArrayEquals(single.toByteArray(), blocks.toByteArray());
        }
    }

    @Test
    public void testFlushAndCloseArePassedOn() throws IOException {
        Target target = new Target();
        AddAsciiOutputStream out = new AddAsciiOutputStream(target);
        out.flush();
        assertEquals(1, target._flushed);
        out.close();
        assertEquals(1, target._closed);
    }
}
