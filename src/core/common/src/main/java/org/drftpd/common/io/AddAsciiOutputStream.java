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

import java.io.IOException;
import java.io.OutputStream;
import java.util.Objects;

/**
 * Passes bytes on to another stream, adding a CR before each LF that does not
 * already follow a CR. The replies to an FTP client go through it.
 */
public class AddAsciiOutputStream extends OutputStream {

    private final OutputStream out;

    // Whether the last byte written was a CR
    private boolean lastWasCr;

    public AddAsciiOutputStream(OutputStream out) {
        this.out = out;
    }

    @Override
    public void write(int b) throws IOException {
        // Only the low eight bits of the value are written
        byte value = (byte) b;
        if (value == '\n' && !lastWasCr) {
            out.write('\r');
        }
        out.write(b);
        lastWasCr = value == '\r';
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        Objects.checkFromIndexSize(off, len, b.length);

        int end = off + len;
        // Start of the bytes that are not yet passed on
        int start = off;
        for (int i = off; i < end; i++) {
            if (b[i] == '\n' && !lastWasCr) {
                if (i > start) {
                    out.write(b, start, i - start);
                }
                out.write('\r');
                // The LF itself goes out with the next run
                start = i;
            }
            lastWasCr = b[i] == '\r';
        }
        if (end > start) {
            out.write(b, start, end - start);
        }
    }

    @Override
    public void flush() throws IOException {
        out.flush();
    }

    @Override
    public void close() throws IOException {
        out.close();
    }
}
