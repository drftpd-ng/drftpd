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

import org.drftpd.master.GlobalContext;
import org.drftpd.master.Master;
import org.drftpd.master.config.ConfigInterface;
import org.drftpd.master.exceptions.FatalException;
import org.drftpd.master.tests.DummyGlobalContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLServerSocketFactory;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The slave listener is bound on master.slave.ip at startup, on the startup thread: a bind failure must stop the
 * master (an exception from bindSlaveListener, thrown out of GlobalContext.init()) instead of only ending the
 * accept thread. The JDK default SSL server socket factory is enough to bind: no handshake happens here.
 */
class SlaveListenerBindTest {

    private final Properties _cfg = new Properties();
    private Object _previous;
    private SlaveManager _manager;

    @BeforeEach
    void setUp() throws Exception {
        _previous = gctxField().get(null);
        DummyGlobalContext gctx = new DummyGlobalContext();
        ConfigInterface config = (ConfigInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ConfigInterface.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getMainProperties")) {
                        return _cfg;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        Field f = GlobalContext.class.getDeclaredField("_config");
        f.setAccessible(true);
        f.set(gctx, config);
        forgetResolvedBindIPs();
        _manager = new SlaveManager("slave listener bind test") {
        };
    }

    @AfterEach
    void tearDown() throws Exception {
        if (_manager._serverSocket != null) {
            _manager._serverSocket.close();
        }
        forgetResolvedBindIPs();
        gctxField().set(null, _previous);
    }

    private static Field gctxField() throws Exception {
        Field f = GlobalContext.class.getDeclaredField("_gctx");
        f.setAccessible(true);
        return f;
    }

    private static void forgetResolvedBindIPs() throws Exception {
        for (String name : new String[]{"_bindIP", "_bindIPSetting", "_slaveBindIP", "_slaveBindIPSetting",
                "_dataBindIP", "_dataBindIPSetting"}) {
            Field f = Master.class.getDeclaredField(name);
            f.setAccessible(true);
            f.set(null, null);
        }
    }

    private void setPort(int port) throws Exception {
        Field f = SlaveManager.class.getDeclaredField("_port");
        f.setAccessible(true);
        f.setInt(_manager, port);
    }

    private void bind() {
        _manager.bindSlaveListener((SSLServerSocketFactory) SSLServerSocketFactory.getDefault());
    }

    @Test
    void bindsToMasterSlaveIp() throws Exception {
        _cfg.setProperty("master.ip", "::1");
        _cfg.setProperty("master.slave.ip", "127.0.0.1");
        setPort(0);
        bind();
        assertEquals(Master.getSlaveBindIP(), _manager._serverSocket.getInetAddress());
        assertEquals(InetAddress.getByName("127.0.0.1"), _manager._serverSocket.getInetAddress());
    }

    @Test
    void unsetMasterSlaveIpBindsToMasterIp() throws Exception {
        _cfg.setProperty("master.ip", "127.0.0.1");
        setPort(0);
        bind();
        assertEquals(InetAddress.getByName("127.0.0.1"), _manager._serverSocket.getInetAddress());
    }

    @Test
    void addressNotOnThisHostIsFatalAndNamesTheKeys() throws Exception {
        // TEST-NET-1 (RFC 5737): a valid address that is not up on this host, like a VPN address before the VPN
        _cfg.setProperty("master.slave.ip", "192.0.2.1");
        setPort(0);
        FatalException e = assertThrows(FatalException.class, this::bind);
        assertTrue(e.getMessage().contains("master.slave.ip"), e.getMessage());
        assertTrue(e.getMessage().contains("master.bindport"), e.getMessage());
        assertTrue(e.getMessage().contains("192.0.2.1"), e.getMessage());
        assertNull(_manager._serverSocket);
    }

    @Test
    void portInUseIsFatalAndNamesTheKeys() throws Exception {
        _cfg.setProperty("master.slave.ip", "127.0.0.1");
        try (ServerSocket taken = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
            setPort(taken.getLocalPort());
            FatalException e = assertThrows(FatalException.class, this::bind);
            assertTrue(e.getMessage().contains("master.bindport"), e.getMessage());
            assertTrue(e.getMessage().contains("127.0.0.1 port " + taken.getLocalPort()), e.getMessage());
        }
    }

    @Test
    void listBindsOneListenerPerAddressOnTheSamePort() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
            port = probe.getLocalPort();
        }
        _cfg.setProperty("master.slave.ip", "127.0.0.1, 127.0.0.2");
        setPort(port);
        try {
            bind();
            assertEquals(2, _manager._serverSockets.size());
            assertSame(_manager._serverSocket, _manager._serverSockets.get(0));
            assertEquals(InetAddress.getByName("127.0.0.1"), _manager._serverSockets.get(0).getInetAddress());
            assertEquals(InetAddress.getByName("127.0.0.2"), _manager._serverSockets.get(1).getInetAddress());
            for (ServerSocket ss : _manager._serverSockets) {
                assertEquals(port, ss.getLocalPort());
            }
        } finally {
            for (ServerSocket ss : _manager._serverSockets) {
                ss.close();
            }
        }
    }

    @Test
    void listWithAnAddressNotOnThisHostIsFatalAndReleasesTheOthers() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
            port = probe.getLocalPort();
        }
        _cfg.setProperty("master.slave.ip", "127.0.0.1,192.0.2.1");
        setPort(port);
        FatalException e = assertThrows(FatalException.class, this::bind);
        assertTrue(e.getMessage().contains("192.0.2.1"), e.getMessage());
        assertTrue(e.getMessage().contains("master.slave.ip"), e.getMessage());
        assertNull(_manager._serverSocket);
        assertTrue(_manager._serverSockets.isEmpty());
        // the listener on 127.0.0.1 was closed
        try (ServerSocket again = new ServerSocket(port, 0, InetAddress.getByName("127.0.0.1"))) {
            assertEquals(port, again.getLocalPort());
        }
    }

    /** A manager that binds with the default SSL factory and records whether its accept thread ran. */
    private static final class RecordingManager extends SlaveManager {
        final CountDownLatch acceptThreadRan = new CountDownLatch(1);

        RecordingManager() {
            super("slave listener startup test");
        }

        @Override
        public void bindSlaveListener() {
            bindSlaveListener((SSLServerSocketFactory) SSLServerSocketFactory.getDefault());
        }

        // run() is what the accept thread executes: record that it was entered, so a thread started before
        // (or despite) a failed bind is seen even if it would have died at once on its own bind attempt
        @Override
        public void run() {
            acceptThreadRan.countDown();
        }
    }

    /** Calls GlobalContext.listenForSlaves(), the startup step that binds and starts the accept thread. */
    private static void listenForSlaves(RecordingManager manager) throws Throwable {
        Field port = SlaveManager.class.getDeclaredField("_port");
        port.setAccessible(true);
        port.setInt(manager, 0);
        GlobalContext gctx = (GlobalContext) gctxField().get(null);
        Field sm = GlobalContext.class.getDeclaredField("_slaveManager");
        sm.setAccessible(true);
        sm.set(gctx, manager);
        Method listen = GlobalContext.class.getDeclaredMethod("listenForSlaves");
        listen.setAccessible(true);
        try {
            listen.invoke(gctx);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Test
    void globalContextStartupPropagatesTheBindFailureAndStartsNoAcceptThread() throws Exception {
        _cfg.setProperty("master.slave.ip", "192.0.2.1");
        RecordingManager manager = new RecordingManager();
        FatalException e = assertThrows(FatalException.class, () -> listenForSlaves(manager));
        assertTrue(e.getMessage().contains("master.slave.ip"), e.getMessage());
        assertFalse(manager.acceptThreadRan.await(1, TimeUnit.SECONDS), "the accept thread was started");
    }

    @Test
    void globalContextStartupStartsTheAcceptThreadAfterASuccessfulBind() throws Throwable {
        // control for the test above: the same seam does see the accept thread when the bind works
        _cfg.setProperty("master.slave.ip", "127.0.0.1");
        RecordingManager manager = new RecordingManager();
        try {
            listenForSlaves(manager);
            assertTrue(manager.acceptThreadRan.await(10, TimeUnit.SECONDS), "the accept thread did not start");
            assertEquals(InetAddress.getByName("127.0.0.1"), manager._serverSocket.getInetAddress());
        } finally {
            if (manager._serverSocket != null) {
                manager._serverSocket.close();
            }
        }
    }
}
