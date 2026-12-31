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

import org.junit.jupiter.api.Test;

import java.net.Inet6Address;
import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The warning logged when a slave without pasv_addr connects from an address clients on the internet can't
 * reach (docs/rfc/0008-bind-addresses-per-role.md, phase 1), and the address source shown by SITE SLAVE.
 */
class PasvAddrWarningTest {

    private static InetAddress ip(String literal) throws Exception {
        return InetAddress.getByName(literal);
    }

    private static String kind(String literal) throws Exception {
        return PasvAddrWarning.nonPublicKind(ip(literal));
    }

    /** ::ffff:a.b.c.d kept as an Inet6Address (InetAddress.getByName turns it into an Inet4Address). */
    private static InetAddress mapped(int a, int b, int c, int d) throws Exception {
        byte[] bytes = new byte[16];
        bytes[10] = (byte) 0xff;
        bytes[11] = (byte) 0xff;
        bytes[12] = (byte) a;
        bytes[13] = (byte) b;
        bytes[14] = (byte) c;
        bytes[15] = (byte) d;
        return Inet6Address.getByAddress(null, bytes, -1);
    }

    @Test
    void rfc1918IsPrivate() throws Exception {
        for (String a : new String[]{"10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.254", "192.168.1.1"}) {
            assertEquals("private", kind(a), a);
        }
        // just outside 172.16.0.0/12
        assertNull(kind("172.15.255.255"));
        assertNull(kind("172.32.0.0"));
    }

    @Test
    void sharedAddressSpaceAndItsEdges() throws Exception {
        assertEquals("shared", kind("100.64.0.0"));
        assertEquals("shared", kind("100.64.0.1"));
        assertEquals("shared", kind("100.100.100.100"));
        assertEquals("shared", kind("100.127.255.255"));
        assertNull(kind("100.63.255.255"));
        assertNull(kind("100.128.0.0"));
    }

    @Test
    void loopback() throws Exception {
        assertEquals("loopback", kind("127.0.0.1"));
        assertEquals("loopback", kind("127.1.2.3"));
        assertEquals("loopback", kind("::1"));
    }

    @Test
    void linkLocal() throws Exception {
        assertEquals("link-local", kind("169.254.1.1"));
        assertEquals("link-local", kind("fe80::1"));
    }

    @Test
    void ipv6UniqueLocalAndSiteLocalArePrivate() throws Exception {
        assertEquals("private", kind("fc00::1"));
        assertEquals("private", kind("fd12:3456::1"));
        assertEquals("private", kind("fec0::1"));
    }

    @Test
    void publicAddresses() throws Exception {
        for (String a : new String[]{"192.0.2.1", "203.0.113.10", "8.8.8.8", "2001:db8::1", "2a00:1450::1"}) {
            assertNull(kind(a), a);
        }
        assertNull(PasvAddrWarning.nonPublicKind(null));
    }

    @Test
    void ipv4MappedIpv6IsClassifiedAsItsIpv4Address() throws Exception {
        assertInstanceOf(Inet6Address.class, mapped(10, 0, 0, 1));
        assertEquals("private", PasvAddrWarning.nonPublicKind(mapped(10, 0, 0, 1)));
        assertEquals("shared", PasvAddrWarning.nonPublicKind(mapped(100, 64, 0, 1)));
        assertEquals("loopback", PasvAddrWarning.nonPublicKind(mapped(127, 0, 0, 1)));
        assertEquals("link-local", PasvAddrWarning.nonPublicKind(mapped(169, 254, 0, 1)));
        assertNull(PasvAddrWarning.nonPublicKind(mapped(203, 0, 113, 10)));
        // the form InetAddress.getByName gives
        assertEquals("private", kind("::ffff:192.168.1.1"));
    }

    @Test
    void warningForAPrivateAddressWithoutPasvAddr() throws Exception {
        String w = PasvAddrWarning.warning("slave1", null, ip("10.8.0.2"));
        assertNotNull(w);
        assertTrue(w.contains("slave1"), w);
        assertTrue(w.contains("10.8.0.2"), w);
        assertTrue(w.contains("private"), w);
        assertTrue(w.contains("SITE SLAVE slave1 SET pasv_addr <address>"), w);
    }

    @Test
    void warningForEveryNonPublicKind() throws Exception {
        for (String a : new String[]{"192.168.1.5", "100.64.0.1", "127.0.0.1", "169.254.3.4", "fd00::2", "fe80::2"}) {
            assertNotNull(PasvAddrWarning.warning("s", null, ip(a)), a);
        }
    }

    @Test
    void noWarningForAPublicAddress() throws Exception {
        assertNull(PasvAddrWarning.warning("slave1", null, ip("203.0.113.10")));
        assertNull(PasvAddrWarning.warning("slave1", null, ip("2001:db8::10")));
        assertNull(PasvAddrWarning.warning("slave1", null, ip("100.128.0.1")));
    }

    @Test
    void noWarningWhenPasvAddrIsSet() throws Exception {
        assertNull(PasvAddrWarning.warning("slave1", "203.0.113.10", ip("10.8.0.2")));
        // set to the private address itself: the admin's choice (clients on that network)
        assertNull(PasvAddrWarning.warning("slave1", "10.8.0.2", ip("10.8.0.2")));
    }

    @Test
    void noWarningWithoutAnAddress() {
        assertNull(PasvAddrWarning.warning("slave1", null, null));
        // and logging it never throws
        PasvAddrWarning.logIfNeeded("slave1", null, null);
    }

    @Test
    void advertisedAddressSource() {
        assertEquals("pasv_addr", PasvAddrWarning.advertisedAddressSource("203.0.113.10"));
        assertEquals("address the slave connected from", PasvAddrWarning.advertisedAddressSource(null));
    }
}
