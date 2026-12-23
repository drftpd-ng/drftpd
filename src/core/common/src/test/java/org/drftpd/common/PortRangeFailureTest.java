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
package org.drftpd.common;

import org.drftpd.common.util.PortRange;
import org.junit.jupiter.api.Test;

import javax.net.ServerSocketFactory;
import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A socket that failed to bind must be closed by PortRange, not left to the garbage collector.
 */
class PortRangeFailureTest {

    @Test
    void failedBindsCloseEverySocketAndTheRangeStillReportsExhaustion() {
        FailingFactory factory = new FailingFactory(new BindException("Address in use"));
        // an IOException, which a slave can report to the master without being set offline
        IOException e = assertThrows(IOException.class,
                () -> new PortRange(40000, 40002, 0).getPort(factory, null));
        assertEquals("PortRange exhausted, no port from 40000 to 40002 is free", e.getMessage());
        assertEquals(3, factory.sockets.size(), "each port of the range is tried once");
        assertTrue(factory.sockets.stream().allMatch(ServerSocket::isClosed));
    }

    @Test
    void otherIoFailuresAlsoCloseTheSocketAndTryTheNextPort() {
        FailingFactory factory = new FailingFactory(new SocketException("Too many open files"));
        assertThrows(IOException.class, () -> new PortRange(40000, 40002, 0).getPort(factory, null));
        assertEquals(3, factory.sockets.size());
        assertTrue(factory.sockets.stream().allMatch(ServerSocket::isClosed));
    }

    @Test
    void failedAnonymousBindClosesTheSocketAndThrowsTheFailure() {
        IOException failure = new BindException("Address in use");
        FailingFactory factory = new FailingFactory(failure);
        IOException e = assertThrows(IOException.class, () -> new PortRange(0).getPort(factory, null));
        assertSame(failure, e);
        assertEquals(1, factory.sockets.size());
        assertTrue(factory.sockets.get(0).isClosed());
    }

    @Test
    void successfulBindIsStillOpen() throws IOException {
        try (ServerSocket ss = new PortRange(0).getPort(ServerSocketFactory.getDefault(), null)) {
            assertFalse(ss.isClosed());
            assertTrue(ss.getLocalPort() > 0);
        }
    }

    private static class FailingFactory extends ServerSocketFactory {
        final List<ServerSocket> sockets = new ArrayList<>();
        final IOException failure;

        FailingFactory(IOException failure) {
            this.failure = failure;
        }

        @Override
        public ServerSocket createServerSocket() throws IOException {
            ServerSocket socket = new ServerSocket() {
                @Override
                public void bind(SocketAddress endpoint, int backlog) throws IOException {
                    throw failure;
                }
            };
            sockets.add(socket);
            return socket;
        }

        @Override
        public ServerSocket createServerSocket(int port) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ServerSocket createServerSocket(int port, int backlog) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ServerSocket createServerSocket(int port, int backlog, InetAddress address) {
            throw new UnsupportedOperationException();
        }
    }
}
