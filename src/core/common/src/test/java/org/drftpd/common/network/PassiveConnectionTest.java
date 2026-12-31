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
package org.drftpd.common.network;

import org.drftpd.common.util.PortRange;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class PassiveConnectionTest {

    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    private static void assertPeerClosed(Socket client) throws IOException {
        client.setSoTimeout(3000);
        InputStream in = client.getInputStream();
        try {
            // -1 (closed) or a reset both mean the other side let go; a timeout means it is still open
            while (in.read() != -1) {
                // drain a possible TLS alert
            }
        } catch (SocketTimeoutException e) {
            fail("the accepted socket was left open");
        } catch (SocketException expected) {
            // connection reset
        }
    }

    private static CompletableFuture<Socket> connectAsync(PassiveConnection pc, String[] ciphers) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return pc.connect(ciphers, null, 0);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private static Throwable failingConnect(PassiveConnection pc, String[] ciphers) throws Exception {
        CompletableFuture<Socket> result = connectAsync(pc, ciphers);
        try (Socket client = new Socket(LOOPBACK, pc.getLocalPort())) {
            client.getOutputStream().write(new byte[] {0x16, 0x03, 0x01, 0x00, 0x05, 1, 2, 3, 4, 5});
            client.getOutputStream().flush();
            Throwable failure;
            try {
                result.get();
                fail("connect() was expected to fail");
                return null;
            } catch (ExecutionException e) {
                failure = e.getCause();
            }
            assertPeerClosed(client);
            return failure;
        }
    }

    private static SSLContext tlsContext() throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, null, null);
        return ctx;
    }

    @Test
    void tlsHandshakeFailureClosesTheAcceptedSocket() throws Exception {
        PassiveConnection pc = new PassiveConnection(tlsContext(), new PortRange(0), false, LOOPBACK);
        Throwable failure = failingConnect(pc, null);
        assertTrue(failure instanceof UncheckedIOException, failure.toString());
    }

    @Test
    void failureWhileConfiguringTlsClosesTheAcceptedSocket() throws Exception {
        PassiveConnection pc = new PassiveConnection(tlsContext(), new PortRange(0), false, LOOPBACK);
        Throwable failure = failingConnect(pc, new String[] {"NO_SUCH_CIPHER_SUITE"});
        assertTrue(failure instanceof IllegalArgumentException, failure.toString());
    }

    @Test
    void plainConnectionStillAcceptsAndReleasesTheListener() throws Exception {
        PassiveConnection pc = new PassiveConnection(null, new PortRange(0), false, LOOPBACK);
        int port = pc.getLocalPort();
        CompletableFuture<Socket> accepted = connectAsync(pc, null);
        try (Socket client = new Socket(LOOPBACK, port);
             Socket server = accepted.get()) {
            assertTrue(server.isConnected());
            assertFalse(server.isClosed());
        }
        // the listening socket is gone after accept
        assertThrows(NullPointerException.class, pc::getLocalPort);
        try (ServerSocket reuse = new ServerSocket(port, 1, LOOPBACK)) {
            assertEquals(port, reuse.getLocalPort());
        }
    }

    @Test
    void abortClosesTheListener() throws Exception {
        PassiveConnection pc = new PassiveConnection(null, new PortRange(0), false, LOOPBACK);
        int port = pc.getLocalPort();
        pc.abort();
        assertThrows(SocketException.class, () -> pc.connect(null, null, 0));
        try (ServerSocket reuse = new ServerSocket(port, 1, LOOPBACK)) {
            assertEquals(port, reuse.getLocalPort());
        }
    }

    @Test
    void abortEndsAWaitingTlsHandshake() throws Exception {
        PassiveConnection pc = new PassiveConnection(tlsContext(), new PortRange(0), false, LOOPBACK);
        CompletableFuture<Socket> result = connectAsync(pc, null);
        // the client connects and never starts TLS
        try (Socket client = new Socket(LOOPBACK, pc.getLocalPort())) {
            Thread.sleep(500);
            assertFalse(result.isDone());
            pc.abort();
            // the handshake timeout is 10 seconds
            assertThrows(ExecutionException.class, () -> result.get(3, TimeUnit.SECONDS));
            assertPeerClosed(client);
        }
    }

    @Test
    void abortAfterConnectLeavesTheSocketOpen() throws Exception {
        PassiveConnection pc = new PassiveConnection(null, new PortRange(0), false, LOOPBACK);
        CompletableFuture<Socket> accepted = connectAsync(pc, null);
        try (Socket client = new Socket(LOOPBACK, pc.getLocalPort());
             Socket server = accepted.get()) {
            pc.abort();
            assertFalse(server.isClosed());
        }
    }
}
