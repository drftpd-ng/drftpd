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
package org.drftpd.common.slave;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketException;

import javax.net.ssl.SSLSocket;

/**
 * @author mog
 * @version $Id$
 */
public abstract class Connection {
    public static final int TIMEOUT = 10000;

    // The socket connect() works on (TCP connect, TLS handshake), until it is handed to the caller
    private Socket _connecting;

    private boolean _aborted;

    public abstract Socket connect(String[] cipherSuites, String[] sslProtocols, int bufferSize) throws IOException;

    protected void setSockOpts(Socket sock) throws IOException {
        /*
         * IPTOS_LOWCOST (0x02)
         * IPTOS_RELIABILITY (0x04)
         * IPTOS_THROUGHPUT (0x08)
         * IPTOS_LOWDELAY (0x10)
         */
        sock.setTrafficClass(0x08);
        sock.setSoTimeout(TIMEOUT);
    }

    public abstract void abort();

    /**
     * To be called by connect() before it waits for the peer on this socket, so that abort() can end the wait.
     */
    protected synchronized void startConnecting(Socket sock) throws IOException {
        if (_aborted) {
            throw new SocketException("abort() was called while connecting");
        }
        _connecting = sock;
    }

    /**
     * To be called by connect() when it is done with the socket: abort() does not close it anymore.
     *
     * @throws IOException if abort() was called in the meantime, the socket is closed then
     */
    protected synchronized void endConnecting() throws IOException {
        _connecting = null;
        if (_aborted) {
            throw new SocketException("abort() was called while connecting");
        }
    }

    /**
     * To be called by abort(): closes the socket connect() is waiting on.
     */
    protected synchronized void abortConnecting() throws IOException {
        _aborted = true;
        Socket sock = _connecting;
        if (sock == null) {
            return;
        }
        if (sock instanceof SSLSocket) {
            try {
                // no waiting for the TLS close, the peer may not answer at all
                sock.setSoLinger(true, 0);
            } catch (SocketException e) {
                // not connected yet
            }
        }
        sock.close();
    }
}
