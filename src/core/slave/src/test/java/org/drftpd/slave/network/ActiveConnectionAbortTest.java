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
package org.drftpd.slave.network;

import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ActiveConnectionAbortTest {

    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    private static ActiveConnection connection(SSLContext ctx, ServerSocket peer) {
        return new ActiveConnection(ctx, new InetSocketAddress(LOOPBACK, peer.getLocalPort()), true, (InetAddress) null);
    }

    private static SSLContext tlsContext() throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, null, null);
        return ctx;
    }

    @Test
    void abortEndsAWaitingTlsHandshake() throws Exception {
        try (ServerSocket peer = new ServerSocket(0, 1, LOOPBACK)) {
            ActiveConnection ac = connection(tlsContext(), peer);
            CompletableFuture<Socket> result = CompletableFuture.supplyAsync(() -> {
                try {
                    return ac.connect(null, null, 0);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            // the peer accepts and never answers the handshake
            try (Socket accepted = peer.accept()) {
                Thread.sleep(500);
                assertFalse(result.isDone());
                ac.abort();
                // the handshake timeout is 10 seconds
                assertThrows(ExecutionException.class, () -> result.get(3, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void abortBeforeConnectMakesItFail() throws Exception {
        try (ServerSocket peer = new ServerSocket(0, 1, LOOPBACK)) {
            ActiveConnection ac = connection(null, peer);
            ac.abort();
            assertThrows(SocketException.class, () -> ac.connect(null, null, 0));
        }
    }

    @Test
    void abortAfterConnectLeavesTheSocketOpen() throws Exception {
        try (ServerSocket peer = new ServerSocket(0, 1, LOOPBACK)) {
            ActiveConnection ac = connection(null, peer);
            try (Socket sock = ac.connect(null, null, 0)) {
                ac.abort();
                assertTrue(sock.isConnected());
                assertFalse(sock.isClosed());
            }
        }
    }
}
