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
package org.drftpd.master;

import org.drftpd.common.util.BindAddressList;
import org.drftpd.master.config.ConfigInterface;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.slavemanagement.SlaveManager;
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
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * RFC 0008 phase 2 on the master: master.data.ip (the master's own passive listeners and active connections) and
 * lists in master.ip, master.slave.ip and master.data.ip.
 */
class MasterDataBindIPTest {

    private final Properties _cfg = new Properties();
    private GlobalContext _previous;

    @BeforeEach
    void setUp() throws Exception {
        _previous = GlobalContext._gctx;
        DummyGlobalContext gctx = new DummyGlobalContext();
        ConfigInterface config = (ConfigInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ConfigInterface.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getMainProperties")) {
                        return _cfg;
                    }
                    if (method.getName().equals("getHideIps")) {
                        return false;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        Field f = GlobalContext.class.getDeclaredField("_config");
        f.setAccessible(true);
        f.set(gctx, config);
        forgetResolvedBindIPs();
    }

    @AfterEach
    void tearDown() throws Exception {
        forgetResolvedBindIPs();
        GlobalContext._gctx = _previous;
    }

    private static void forgetResolvedBindIPs() throws Exception {
        for (String name : new String[]{"_bindIP", "_bindIPSetting", "_slaveBindIP", "_slaveBindIPSetting",
                "_dataBindIP", "_dataBindIPSetting"}) {
            Field f = Master.class.getDeclaredField(name);
            f.setAccessible(true);
            f.set(null, null);
        }
    }

    private static InetAddress ip(String literal) throws Exception {
        return InetAddress.getByName(literal);
    }

    private static boolean ipv6LoopbackBindable() {
        try (Socket s = new Socket()) {
            s.bind(new java.net.InetSocketAddress(InetAddress.getByName("::1"), 0));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // No behaviour change without the new key: the data sockets use master.ip, as before (pinned for master.ip
    // unset, one address and a host name, as the RFC's compatibility section asks)

    @Test
    void unsetDataIpIsMasterIpUnset() {
        assertTrue(Master.getDataBindIPs().isAllInterfaces());
        assertNull(Master.getBindIP());
    }

    @Test
    void unsetDataIpIsMasterIpAddress() throws Exception {
        _cfg.setProperty("master.ip", "127.0.0.1");
        assertSame(Master.getBindIPs(), Master.getDataBindIPs());
        assertEquals(ip("127.0.0.1"), Master.getDataBindIPs().forPeer(ip("192.0.2.7")));
    }

    @Test
    void unsetDataIpIsMasterIpHostName() throws Exception {
        _cfg.setProperty("master.ip", "localhost");
        assertSame(Master.getBindIPs(), Master.getDataBindIPs());
        assertEquals(Master.getBindIP(), Master.getDataBindIPs().first());
    }

    @Test
    void emptyDataIpIsMasterIp() {
        _cfg.setProperty("master.ip", "127.0.0.1");
        _cfg.setProperty("master.data.ip", " ");
        assertSame(Master.getBindIPs(), Master.getDataBindIPs());
    }

    // master.data.ip set

    @Test
    void dataIpOverridesMasterIp() throws Exception {
        _cfg.setProperty("master.ip", "127.0.0.2");
        _cfg.setProperty("master.data.ip", "127.0.0.1");
        assertEquals(List.of(ip("127.0.0.1")), Master.getDataBindIPs().getAddresses());
        assertEquals(ip("127.0.0.2"), Master.getBindIP());
    }

    @Test
    void starIsAllInterfacesEvenWithMasterIp() {
        _cfg.setProperty("master.ip", "127.0.0.1");
        _cfg.setProperty("master.data.ip", "*");
        assertTrue(Master.getDataBindIPs().isAllInterfaces());
    }

    @Test
    void dataIpListPicksTheAddressOfThePeersFamily() throws Exception {
        assumeTrue(ipv6LoopbackBindable(), "::1 is not available on this host");
        _cfg.setProperty("master.data.ip", "127.0.0.1, ::1");
        BindAddressList data = Master.getDataBindIPs();
        assertEquals(ip("127.0.0.1"), data.forPeer(ip("192.0.2.7")));
        assertEquals(ip("::1"), data.forPeer(ip("2001:db8::7")));
    }

    @Test
    void dataIpWithoutThePeersFamilyRefusesTheConnection() throws Exception {
        _cfg.setProperty("master.data.ip", "127.0.0.1");
        IOException e = assertThrows(IOException.class, () -> Master.getDataBindIPs().forPeer(ip("2001:db8::7")));
        assertEquals("No local IPv6 address for this connection", e.getMessage());
    }

    @Test
    void invalidDataIpIsRefused() {
        _cfg.setProperty("master.data.ip", "127.0.0.1,no.such.host.invalid");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, Master::getDataBindIPs);
        assertTrue(e.getMessage().contains("master.data.ip='127.0.0.1,no.such.host.invalid' in master.conf"),
                e.getMessage());
        // refused every time, never cached
        assertThrows(IllegalArgumentException.class, Master::getDataBindIPs);
    }

    @Test
    void dataIpNotOnThisHostIsRefusedAtStartup() {
        // TEST-NET-1 (RFC 5737): the test bind catches it at startup, not at the first transfer
        _cfg.setProperty("master.data.ip", "192.0.2.1");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, Master::getDataBindIPs);
        assertTrue(e.getMessage().contains("master.data.ip='192.0.2.1'"), e.getMessage());
        assertTrue(e.getMessage().contains("192.0.2.1 can't be bound"), e.getMessage());
    }

    @Test
    void masterIpAddressNotOnThisHostIsNotTestBoundForData() throws Exception {
        // master.data.ip unset and one master.ip address: as before, only the FTP and slave listeners bind it
        _cfg.setProperty("master.ip", "192.0.2.1");
        assertEquals(List.of(ip("192.0.2.1")), Master.getDataBindIPs().getAddresses());
    }

    @Test
    void masterIpListIsTestBoundForData() {
        _cfg.setProperty("master.ip", "127.0.0.1,192.0.2.1");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, Master::getDataBindIPs);
        assertTrue(e.getMessage().contains("master.ip='127.0.0.1,192.0.2.1'"), e.getMessage());
    }

    // Lists in master.ip

    @Test
    void masterIpListIsTheDefaultOfBothRoles() throws Exception {
        _cfg.setProperty("master.ip", "127.0.0.1,::1");
        List<InetAddress> both = List.of(ip("127.0.0.1"), ip("::1"));
        assertEquals(both, Master.getBindIPs().getAddresses());
        assertEquals(ip("127.0.0.1"), Master.getBindIP());
        assertEquals(both, Master.getSlaveBindIPs().getAddresses());
        assumeTrue(ipv6LoopbackBindable(), "::1 is not available on this host");
        assertEquals(both, Master.getDataBindIPs().getAddresses());
    }

    @Test
    void masterIpListWithADuplicateIsRefused() {
        _cfg.setProperty("master.ip", "127.0.0.1,127.0.0.1");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, Master::getBindIPs);
        assertTrue(e.getMessage().contains("master.ip='127.0.0.1,127.0.0.1' in master.conf"), e.getMessage());
    }

    // Reload

    @Test
    void reloadReportsAChangedDataIpAndKeepsTheStartupAddresses() throws Exception {
        _cfg.setProperty("master.data.ip", "127.0.0.1");
        BindAddressList startup = Master.getDataBindIPs();

        Properties reloaded = new Properties();
        reloaded.setProperty("master.data.ip", "*");
        assertEquals(List.of("master.data.ip"), Master.checkBindIPOnReload(reloaded));
        assertSame(startup, Master.getDataBindIPs());
    }

    @Test
    void reloadWithTheSameListReportsNothing() {
        _cfg.setProperty("master.ip", "127.0.0.1,::1");
        Master.getSlaveBindIPs();
        Properties reloaded = new Properties();
        reloaded.setProperty("master.ip", " 127.0.0.1,::1 ");
        assertEquals(List.of(), Master.checkBindIPOnReload(reloaded));
    }

    // FTP listener: one socket per master.ip address, all on master.port

    @Test
    void ftpListenerBindsEveryAddressOnTheSamePort() throws Exception {
        assumeTrue(ipv6LoopbackBindable(), "::1 is not available on this host");
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        List<ServerSocket> servers = Master.bindFtpListeners(
                BindAddressList.resolve(props("master.ip", "127.0.0.1,::1"), "master.ip", "master.conf"), port);
        try {
            assertEquals(2, servers.size());
            assertEquals(ip("127.0.0.1"), servers.get(0).getInetAddress());
            assertEquals(ip("::1"), servers.get(1).getInetAddress());
            for (ServerSocket s : servers) {
                assertEquals(port, s.getLocalPort());
                assertEquals(1000, s.getSoTimeout());
            }
        } finally {
            for (ServerSocket s : servers) {
                s.close();
            }
        }
    }

    @Test
    void ftpListenerWithOneAddressIsAsBefore() throws Exception {
        List<ServerSocket> servers = Master.bindFtpListeners(
                BindAddressList.resolve(props("master.ip", "127.0.0.1"), "master.ip", "master.conf"), 0);
        try {
            assertEquals(1, servers.size());
            assertEquals(ip("127.0.0.1"), servers.get(0).getInetAddress());
        } finally {
            servers.get(0).close();
        }
    }

    @Test
    void ftpListenerFailureClosesTheSocketsAlreadyBound() throws Exception {
        try (ServerSocket taken = new ServerSocket(0, 0, ip("127.0.0.2"))) {
            int port = taken.getLocalPort();
            BindAddressList list = BindAddressList.resolve(props("master.ip", "127.0.0.1,127.0.0.2"), "master.ip",
                    "master.conf");
            assertThrows(IOException.class, () -> Master.bindFtpListeners(list, port));
            // 127.0.0.1 was bound first and must have been released
            try (ServerSocket again = new ServerSocket(port, 0, ip("127.0.0.1"))) {
                assertEquals(port, again.getLocalPort());
            }
        }
    }

    private static Properties props(String key, String value) {
        Properties p = new Properties();
        p.setProperty(key, value);
        return p;
    }

    @Test
    void anErrorOnOneConnectionOnlyClosesThatConnection() throws Exception {
        for (Throwable t : List.of(new OutOfMemoryError("test"), new IllegalStateException("test"),
                new IOException("test"))) {
            Socket sock = new Socket();
            assertDoesNotThrow(() -> Master.startConnection(sock, s -> {
                if (t instanceof Error e) {
                    throw e;
                }
                if (t instanceof RuntimeException e) {
                    throw e;
                }
                throw (IOException) t;
            }));
            assertTrue(sock.isClosed());
        }
        Socket good = new Socket();
        Master.startConnection(good, s -> { });
        assertFalse(good.isClosed());
        good.close();
    }

    @Test
    void aConnectionThatCannotBeStartedIsNotLeftRegistered() {
        ((DummyGlobalContext) GlobalContext._gctx).setSlaveManager(new SlaveManager("test") {
            @Override
            public void addShutdownHook() {
                // the constructor of Master asks for it, a test JVM needs none
            }
        });
        Master master = new Master();
        BaseFtpConnection conn = new BaseFtpConnection() { };
        assertThrows(OutOfMemoryError.class, () -> master.execute(conn, r -> {
            throw new OutOfMemoryError("unable to create native thread");
        }));
        assertEquals(List.of(), master.getConnections());
        master.execute(conn, r -> { });
        assertEquals(List.of(conn), master.getConnections());
    }

    @Test
    void acceptFailureOnAnOpenListenerIsRetried() throws Exception {
        try (ServerSocket s = new ServerSocket(0, 0, ip("127.0.0.1"))) {
            assertTrue(Master.acceptFailed(s, new IOException("Too many open files")));
            assertFalse(s.isClosed());
        }
    }

    @Test
    void acceptFailureOnAClosedListenerStopsTheMaster() throws Exception {
        ServerSocket s = new ServerSocket(0, 0, ip("127.0.0.1"));
        s.close();
        assertFalse(Master.acceptFailed(s, new IOException("Socket closed")));
    }
}
