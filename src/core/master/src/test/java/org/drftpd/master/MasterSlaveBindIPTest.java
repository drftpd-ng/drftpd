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

import org.drftpd.master.config.ConfigInterface;
import org.drftpd.master.tests.DummyGlobalContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * master.slave.ip: the address of the slave listener (master.bindport), docs/rfc/0008-bind-addresses-per-role.md
 * phase 1. Unset, it is master.ip's address, as before the setting existed.
 */
class MasterSlaveBindIPTest {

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

    // No behaviour change without master.slave.ip: the slave listener binds where master.ip says

    @Test
    void unsetFollowsMasterIpUnset() {
        assertNull(Master.getBindIP());
        assertNull(Master.getSlaveBindIP());
    }

    @Test
    void unsetFollowsMasterIpAddress() throws Exception {
        _cfg.setProperty("master.ip", "127.0.0.1");
        assertEquals(InetAddress.getByName("127.0.0.1"), Master.getSlaveBindIP());
        assertSame(Master.getBindIP(), Master.getSlaveBindIP());
    }

    @Test
    void unsetFollowsMasterIpHostName() throws Exception {
        _cfg.setProperty("master.ip", "localhost");
        assertEquals(InetAddress.getByName("localhost"), Master.getSlaveBindIP());
        assertSame(Master.getBindIP(), Master.getSlaveBindIP());
    }

    @Test
    void emptyFollowsMasterIp() throws Exception {
        _cfg.setProperty("master.ip", "127.0.0.1");
        _cfg.setProperty("master.slave.ip", "");
        assertSame(Master.getBindIP(), Master.getSlaveBindIP());
        assertEquals(InetAddress.getByName("127.0.0.1"), Master.getSlaveBindIP());
    }

    // master.slave.ip set

    @Test
    void addressOverridesMasterIp() throws Exception {
        _cfg.setProperty("master.ip", "127.0.0.1");
        _cfg.setProperty("master.slave.ip", "::1");
        assertEquals(InetAddress.getByName("::1"), Master.getSlaveBindIP());
        // master.ip itself is unchanged
        assertEquals(InetAddress.getByName("127.0.0.1"), Master.getBindIP());
    }

    @Test
    void addressWithMasterIpUnset() throws Exception {
        _cfg.setProperty("master.slave.ip", "127.0.0.1");
        assertEquals(InetAddress.getByName("127.0.0.1"), Master.getSlaveBindIP());
        assertNull(Master.getBindIP());
    }

    @Test
    void hostNameIsResolved() throws Exception {
        _cfg.setProperty("master.slave.ip", "localhost");
        assertEquals(InetAddress.getByName("localhost"), Master.getSlaveBindIP());
    }

    @Test
    void starMeansAllInterfacesEvenWithMasterIp() {
        _cfg.setProperty("master.ip", "127.0.0.1");
        _cfg.setProperty("master.slave.ip", "*");
        assertNull(Master.getSlaveBindIP());
        assertNotNull(Master.getBindIP());
    }

    @Test
    void listIsAcceptedInPhase2() throws Exception {
        // phase 1 refused a list ("not supported yet"); phase 2 binds every address
        _cfg.setProperty("master.slave.ip", "127.0.0.1,::1");
        assertEquals(List.of(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("::1")),
                Master.getSlaveBindIPs().getAddresses());
        assertEquals(InetAddress.getByName("127.0.0.1"), Master.getSlaveBindIP());
    }

    @Test
    void invalidValueIsRefusedNotAllInterfaces() {
        _cfg.setProperty("master.slave.ip", "no.such.host.invalid");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, Master::getSlaveBindIP,
                "an invalid master.slave.ip must stop the master");
        assertTrue(e.getMessage().contains("master.slave.ip='no.such.host.invalid'"), e.getMessage());
        assertTrue(e.getMessage().contains("master.conf"), e.getMessage());
        // refused every time, never cached
        assertThrows(IllegalArgumentException.class, Master::getSlaveBindIP);
    }

    @Test
    void invalidMasterIpIsRefusedEvenWhenMasterSlaveIpIsSet() {
        _cfg.setProperty("master.ip", "no.such.host.invalid");
        _cfg.setProperty("master.slave.ip", "127.0.0.1");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, Master::getSlaveBindIP);
        assertTrue(e.getMessage().contains("master.ip='no.such.host.invalid'"), e.getMessage());
    }

    // Startup only

    @Test
    void resolvedOnceAndKeptAfterMasterConfChanges() throws Exception {
        _cfg.setProperty("master.slave.ip", "127.0.0.1");
        InetAddress first = Master.getSlaveBindIP();
        assertEquals(InetAddress.getByName("127.0.0.1"), first);

        _cfg.setProperty("master.slave.ip", "::1");
        assertSame(first, Master.getSlaveBindIP());
        _cfg.setProperty("master.slave.ip", "*");
        assertSame(first, Master.getSlaveBindIP());
        _cfg.setProperty("master.slave.ip", "no.such.host.invalid");
        assertSame(first, Master.getSlaveBindIP());
    }

    @Test
    void reloadReportsAChangedMasterSlaveIp() {
        _cfg.setProperty("master.ip", "127.0.0.1");
        _cfg.setProperty("master.slave.ip", "127.0.0.1");
        InetAddress first = Master.getSlaveBindIP();

        Properties reloaded = new Properties();
        reloaded.setProperty("master.ip", "127.0.0.1");
        reloaded.setProperty("master.slave.ip", "::1");
        assertEquals(List.of("master.slave.ip"), Master.checkBindIPOnReload(reloaded));
        assertSame(first, Master.getSlaveBindIP());

        // commented out: a change too (the default would be master.ip's address)
        reloaded.remove("master.slave.ip");
        assertEquals(List.of("master.slave.ip"), Master.checkBindIPOnReload(reloaded));
    }

    @Test
    void reloadReportsBothKeys() {
        _cfg.setProperty("master.ip", "127.0.0.1");
        Master.getSlaveBindIP();

        Properties reloaded = new Properties();
        reloaded.setProperty("master.ip", "::1");
        reloaded.setProperty("master.slave.ip", "*");
        assertEquals(List.of("master.ip", "master.slave.ip"), Master.checkBindIPOnReload(reloaded));
    }

    @Test
    void reloadWithoutChangeReportsNothing() {
        _cfg.setProperty("master.ip", "127.0.0.1");
        _cfg.setProperty("master.slave.ip", " * ");
        Master.getSlaveBindIP();

        Properties reloaded = new Properties();
        reloaded.setProperty("master.ip", "127.0.0.1");
        reloaded.setProperty("master.slave.ip", "*");
        assertEquals(List.of(), Master.checkBindIPOnReload(reloaded));
    }

    @Test
    void reloadBeforeStartupReportsNothing() {
        Properties reloaded = new Properties();
        reloaded.setProperty("master.slave.ip", "::1");
        assertEquals(List.of(), Master.checkBindIPOnReload(reloaded));
        assertEquals(List.of(), Master.checkBindIPOnReload(null));
    }
}
