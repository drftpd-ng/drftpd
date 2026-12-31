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
package org.drftpd.common.util;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class BindAddressTest {

    private static Properties props(String value) {
        Properties p = new Properties();
        if (value != null) {
            p.setProperty("bind.ip", value);
        }
        return p;
    }

    @Test
    void unsetOrEmptyMeansAllInterfaces() {
        assertNull(BindAddress.resolve(props(null), "bind.ip", "slave.conf"));
        assertNull(BindAddress.resolve(props(""), "bind.ip", "slave.conf"));
        assertNull(BindAddress.resolve(props("   "), "bind.ip", "slave.conf"));
    }

    @Test
    void literalAddressesAreUsed() throws Exception {
        assertEquals(InetAddress.getByName("127.0.0.1"), BindAddress.resolve(props("127.0.0.1"), "bind.ip", "slave.conf"));
        assertEquals(InetAddress.getByName("::1"), BindAddress.resolve(props("::1"), "bind.ip", "slave.conf"));
        assertEquals(InetAddress.getByName("0.0.0.0"), BindAddress.resolve(props("0.0.0.0"), "bind.ip", "slave.conf"));
    }

    @Test
    void surroundingSpacesAreIgnored() throws Exception {
        assertEquals(InetAddress.getByName("127.0.0.1"), BindAddress.resolve(props(" 127.0.0.1 "), "bind.ip", "slave.conf"));
    }

    @Test
    void unresolvableValueIsRefusedNamingKeyValueAndFile() {
        Properties p = new Properties();
        p.setProperty("master.ip", "no.such.host.invalid");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> BindAddress.resolve(p, "master.ip", "master.conf"));
        assertTrue(e.getMessage().contains("master.ip='no.such.host.invalid'"), e.getMessage());
        assertTrue(e.getMessage().contains("master.conf"), e.getMessage());
    }

    @Test
    void malformedAddressesAreRefused() {
        for (String bad : new String[]{"300.1.1.1", "127.0.0.1.5"}) {
            assertThrows(IllegalArgumentException.class, () -> BindAddress.resolve(props(bad), "bind.ip", "slave.conf"), bad);
        }
    }

    // Characterization (RFC 0008 phase 2 keeps one value in master.ip / bind.ip read exactly as before)

    @Test
    void singleValueWithANumericZoneIdIsAcceptedAsBefore() throws Exception {
        // phase 1 refuses zone ids in the role keys only: master.ip and bind.ip keep accepting them
        assertEquals(InetAddress.getByName("fe80::1%1"), BindAddress.resolve(props("fe80::1%1"), "bind.ip", "slave.conf"));
    }

    @Test
    void singleHostNameGivesItsFirstAddress() throws Exception {
        assertEquals(InetAddress.getByName("localhost"), BindAddress.resolve(props("localhost"), "bind.ip", "slave.conf"));
    }

    // master.slave.ip: a role key that defaults to master.ip

    private static Properties role(String value) {
        Properties p = new Properties();
        if (value != null) {
            p.setProperty("master.slave.ip", value);
        }
        return p;
    }

    @Test
    void roleUnsetOrEmptyUsesTheFallback() throws Exception {
        InetAddress masterIP = InetAddress.getByName("192.0.2.1");
        assertSame(masterIP, BindAddress.resolveRole(role(null), "master.slave.ip", "master.conf", masterIP));
        assertSame(masterIP, BindAddress.resolveRole(role(""), "master.slave.ip", "master.conf", masterIP));
        assertSame(masterIP, BindAddress.resolveRole(role("  "), "master.slave.ip", "master.conf", masterIP));
        // master.ip unset (all interfaces): the role key unset is all interfaces too
        assertNull(BindAddress.resolveRole(role(null), "master.slave.ip", "master.conf", null));
    }

    @Test
    void roleStarMeansAllInterfacesWhateverTheFallback() throws Exception {
        InetAddress masterIP = InetAddress.getByName("192.0.2.1");
        assertNull(BindAddress.resolveRole(role("*"), "master.slave.ip", "master.conf", masterIP));
        assertNull(BindAddress.resolveRole(role(" * "), "master.slave.ip", "master.conf", masterIP));
        assertNull(BindAddress.resolveRole(role("*"), "master.slave.ip", "master.conf", null));
    }

    @Test
    void roleAddressOverridesTheFallback() throws Exception {
        InetAddress masterIP = InetAddress.getByName("192.0.2.1");
        assertEquals(InetAddress.getByName("10.8.0.1"),
                BindAddress.resolveRole(role("10.8.0.1"), "master.slave.ip", "master.conf", masterIP));
        assertEquals(InetAddress.getByName("::1"),
                BindAddress.resolveRole(role(" ::1 "), "master.slave.ip", "master.conf", null));
    }

    @Test
    void roleHostNameIsResolved() throws Exception {
        assertEquals(InetAddress.getByName("localhost"),
                BindAddress.resolveRole(role("localhost"), "master.slave.ip", "master.conf", null));
    }

    @Test
    void roleListIsRefused() {
        for (String list : new String[]{"10.8.0.1,192.0.2.1", "10.8.0.1, ::1", "*,10.8.0.1", "10.8.0.1,"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> BindAddress.resolveRole(role(list), "master.slave.ip", "master.conf", null), list);
            assertTrue(e.getMessage().contains("master.slave.ip='" + list + "'"), e.getMessage());
            assertTrue(e.getMessage().contains("master.conf"), e.getMessage());
            assertTrue(e.getMessage().contains("lists of addresses are not supported yet"), e.getMessage());
        }
    }

    @Test
    void roleZoneIdIsRefusedNamingKeyValueAndFile() {
        // InetAddress.getByName accepts these, the RFC refuses them
        for (String scoped : new String[]{"fe80::1%eth0", "fe80::1%1", " fe80::1%1 ", "::1%1"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> BindAddress.resolveRole(role(scoped), "master.slave.ip", "master.conf", null), scoped);
            assertTrue(e.getMessage().contains("master.slave.ip='" + scoped + "'"), e.getMessage());
            assertTrue(e.getMessage().contains("master.conf"), e.getMessage());
            assertTrue(e.getMessage().contains("zone id"), e.getMessage());
        }
    }

    @Test
    void roleUnscopedIpv6IsAccepted() throws Exception {
        assertEquals(InetAddress.getByName("fd00::1"),
                BindAddress.resolveRole(role("fd00::1"), "master.slave.ip", "master.conf", null));
    }

    @Test
    void roleIpv4MappedValueIsAcceptedAsIpv4() throws Exception {
        InetAddress a = BindAddress.resolveRole(role("::ffff:10.8.0.1"), "master.slave.ip", "master.conf", null);
        assertEquals(InetAddress.getByName("10.8.0.1"), a);
        assertInstanceOf(java.net.Inet4Address.class, a);
    }

    @Test
    void roleInvalidValueIsRefusedNamingKeyValueAndFile() {
        for (String bad : new String[]{"no.such.host.invalid", "300.1.1.1", "127.0.0.1.5"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> BindAddress.resolveRole(role(bad), "master.slave.ip", "master.conf", null), bad);
            assertTrue(e.getMessage().contains("master.slave.ip='" + bad + "'"), e.getMessage());
            assertTrue(e.getMessage().contains("master.conf"), e.getMessage());
        }
    }
}
