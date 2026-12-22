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
package org.drftpd.master.slavemanagement;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputFilter;

/**
 * Restricts what a slave connection may send before it has been authenticated.
 * <p>
 * Until {@link #authenticated()} is called only the slave name (a single {@link String})
 * is accepted. Afterwards the decision is left to the JVM-wide serial filter, if any.
 * <p>
 * {@link java.io.ObjectInputStream} does not consult the filter for plain Strings, so the
 * number of bytes read before authentication is also capped by the stream returned by
 * {@link #limit(InputStream)}.
 */
public class SlaveHandshakeFilter implements ObjectInputFilter {

    public static final long MAX_HANDSHAKE_BYTES = 1024;

    private volatile boolean _authenticated = false;

    /**
     * Called once the slave passed the checks, allows the rest of the protocol to be read.
     */
    public void authenticated() {
        _authenticated = true;
    }

    /**
     * @return a stream that fails once more than {@link #MAX_HANDSHAKE_BYTES} have been read
     * before {@link #authenticated()} is called
     */
    public InputStream limit(InputStream in) {
        return new FilterInputStream(in) {
            private long _count = 0;

            private void count(long n) throws IOException {
                if (_authenticated || n <= 0) {
                    return;
                }
                _count += n;
                if (_count > MAX_HANDSHAKE_BYTES) {
                    throw new IOException("Slave sent more than " + MAX_HANDSHAKE_BYTES + " bytes before authentication");
                }
            }

            @Override
            public int read() throws IOException {
                int b = super.read();
                if (b != -1) {
                    count(1);
                }
                return b;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n = super.read(b, off, len);
                count(n);
                return n;
            }

            @Override
            public long skip(long n) throws IOException {
                long skipped = super.skip(n);
                count(skipped);
                return skipped;
            }
        };
    }

    @Override
    public Status checkInput(FilterInfo info) {
        if (_authenticated) {
            ObjectInputFilter serialFilter = ObjectInputFilter.Config.getSerialFilter();
            return serialFilter != null ? serialFilter.checkInput(info) : Status.UNDECIDED;
        }
        if (info.serialClass() == String.class && info.arrayLength() < 0 && info.depth() <= 1
                && info.references() <= 1 && info.streamBytes() <= MAX_HANDSHAKE_BYTES) {
            return Status.ALLOWED;
        }
        return Status.REJECTED;
    }
}
