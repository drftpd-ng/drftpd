/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */
package org.drftpd.master;

import org.drftpd.master.config.ConfigInterface;
import org.drftpd.master.tests.DummyGlobalContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * One failed connection, or a passing error of the listener, must not end the FTP listener.
 */
class MasterAcceptTest {

    private GlobalContext _previous;

    @BeforeEach
    void setUp() throws Exception {
        _previous = GlobalContext._gctx;
        DummyGlobalContext gctx = new DummyGlobalContext();
        ConfigInterface config = (ConfigInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ConfigInterface.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getHideIps")) {
                        return false;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        Field f = GlobalContext.class.getDeclaredField("_config");
        f.setAccessible(true);
        f.set(gctx, config);
    }

    @AfterEach
    void tearDown() {
        GlobalContext._gctx = _previous;
    }

    @Test
    void anErrorOnOneConnectionOnlyClosesThatConnection() throws Exception {
        List<Master.ConnectionStarter> failing = List.of(
                s -> { throw new OutOfMemoryError("test"); },
                s -> { throw new IllegalStateException("test"); },
                s -> { throw new IOException("test"); });
        for (Master.ConnectionStarter starter : failing) {
            Socket sock = new Socket();
            assertDoesNotThrow(() -> Master.startConnection(sock, starter));
            assertTrue(sock.isClosed());
        }
        try (Socket good = new Socket()) {
            Master.startConnection(good, s -> { });
            assertFalse(good.isClosed());
        }
    }

    @Test
    void acceptFailureOnAnOpenListenerIsRetried() throws Exception {
        try (ServerSocket s = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            assertTrue(Master.acceptFailed(s, new IOException("Too many open files")));
            assertFalse(s.isClosed());
        }
    }

    @Test
    void acceptFailureOnAClosedListenerStopsTheMaster() throws Exception {
        ServerSocket s = new ServerSocket(0, 0, InetAddress.getLoopbackAddress());
        s.close();
        assertFalse(Master.acceptFailed(s, new IOException("Socket closed")));
    }
}
