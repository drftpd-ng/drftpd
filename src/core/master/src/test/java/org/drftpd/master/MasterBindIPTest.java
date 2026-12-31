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
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * master.ip as seen by the four users of Master.getBindIP() (FTP listener, slave listener, master PASV
 * listeners, master active connections). Only the public getBindIP() is used, so the characterization
 * tests also run against the code before the fix.
 */
class MasterBindIPTest {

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
        forgetResolvedBindIP();
    }

    @AfterEach
    void tearDown() throws Exception {
        forgetResolvedBindIP();
        GlobalContext._gctx = _previous;
    }

    /** Clears the address resolved at startup, when the code under test keeps one. */
    private static void forgetResolvedBindIP() throws Exception {
        for (String name : new String[]{"_bindIP", "_bindIPSetting", "_slaveBindIP", "_slaveBindIPSetting",
                "_dataBindIP", "_dataBindIPSetting"}) {
            try {
                Field f = Master.class.getDeclaredField(name);
                f.setAccessible(true);
                f.set(null, null);
            } catch (NoSuchFieldException e) {
                // nothing cached by this version
            }
        }
    }

    @Test
    void unsetMeansAllInterfaces() {
        assertNull(Master.getBindIP());
    }

    @Test
    void emptyMeansAllInterfaces() {
        _cfg.setProperty("master.ip", "");
        assertNull(Master.getBindIP());
    }

    @Test
    void ipv4LiteralIsUsed() throws Exception {
        _cfg.setProperty("master.ip", "127.0.0.1");
        assertEquals(InetAddress.getByName("127.0.0.1"), Master.getBindIP());
    }

    @Test
    void ipv6LiteralIsUsed() throws Exception {
        _cfg.setProperty("master.ip", "::1");
        assertEquals(InetAddress.getByName("::1"), Master.getBindIP());
    }

    @Test
    void unresolvableValueIsRefusedNotAllInterfaces() {
        _cfg.setProperty("master.ip", "no.such.host.invalid");
        InetAddress[] got = new InetAddress[1];
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> got[0] = Master.getBindIP(),
                "an invalid master.ip must stop the master, not fall back to all interfaces");
        assertTrue(e.getMessage().contains("master.ip='no.such.host.invalid'"), e.getMessage());
        // refused every time, never cached as "all interfaces"
        assertThrows(IllegalArgumentException.class, Master::getBindIP);
    }

    @Test
    void resolvedOnceAndKeptAfterMasterConfChanges() throws Exception {
        _cfg.setProperty("master.ip", "127.0.0.1");
        InetAddress first = Master.getBindIP();
        assertEquals(InetAddress.getByName("127.0.0.1"), first);

        // what a SITE RELOAD of master.conf does: the listeners already use the startup address
        _cfg.setProperty("master.ip", "::1");
        assertSame(first, Master.getBindIP());
        _cfg.remove("master.ip");
        assertSame(first, Master.getBindIP());
        _cfg.setProperty("master.ip", "no.such.host.invalid");
        assertSame(first, Master.getBindIP());
    }

    @Test
    void reloadBeforeStartupNeedsNoRestart() {
        // master.ip not resolved yet: nothing to compare with
        _cfg.setProperty("master.ip", "127.0.0.1");
        assertTrue(Master.checkBindIPOnReload(_cfg).isEmpty());
        assertTrue(Master.checkBindIPOnReload(null).isEmpty());
    }

    @Test
    void reloadWithUnchangedValueNeedsNoRestart() throws Exception {
        _cfg.setProperty("master.ip", "127.0.0.1");
        InetAddress startup = Master.getBindIP();
        Properties reloaded = new Properties();
        reloaded.setProperty("master.ip", " 127.0.0.1 ");
        assertTrue(Master.checkBindIPOnReload(reloaded).isEmpty());
        assertSame(startup, Master.getBindIP());
    }

    @Test
    void reloadWithUnsetValueStillUnsetNeedsNoRestart() {
        assertNull(Master.getBindIP());
        assertTrue(Master.checkBindIPOnReload(new Properties()).isEmpty());
        assertNull(Master.getBindIP());
    }

    @Test
    void reloadWithChangedValueNeedsRestartAndKeepsStartupAddress() throws Exception {
        _cfg.setProperty("master.ip", "127.0.0.1");
        InetAddress startup = Master.getBindIP();

        _cfg.setProperty("master.ip", "::1");
        assertTrue(Master.checkBindIPOnReload(_cfg).contains("master.ip"));
        assertSame(startup, Master.getBindIP());

        _cfg.remove("master.ip");
        assertTrue(Master.checkBindIPOnReload(_cfg).contains("master.ip"), "unsetting master.ip also needs a restart");
        assertSame(startup, Master.getBindIP());

        _cfg.setProperty("master.ip", "no.such.host.invalid");
        assertTrue(Master.checkBindIPOnReload(_cfg).contains("master.ip"), "a reload must not resolve, nor fail on, the new value");
        assertSame(startup, Master.getBindIP());
    }

    @Test
    void reloadSettingAnAddressWhenStartedOnAllInterfacesNeedsRestart() {
        assertNull(Master.getBindIP());
        _cfg.setProperty("master.ip", "127.0.0.1");
        assertTrue(Master.checkBindIPOnReload(_cfg).contains("master.ip"));
        assertNull(Master.getBindIP(), "still on all interfaces until the restart");
    }
}
