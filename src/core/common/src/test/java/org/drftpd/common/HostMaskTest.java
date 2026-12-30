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

import org.drftpd.common.util.HostMask;
import org.drftpd.common.util.HostMaskCollection;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.regex.PatternSyntaxException;

import static org.junit.jupiter.api.Assertions.*;


/**
 * @author zubov
 * @version $Id$
 */
public class HostMaskTest {

    @Test
    public void testMatchesHost() throws Exception {
        HostMask h = new HostMask("*@1.1.1.1");
        assertTrue(h.matchesHost(InetAddress.getByName("1.1.1.1")));
        assertFalse(h.matchesHost(InetAddress.getByName("1.1.1.2")));
        h = new HostMask("1.*.*.*");
        assertTrue(h.matchesHost(InetAddress.getByName("1.2.3.4")));
        assertFalse(h.matchesHost(InetAddress.getByName("2.2.3.4")));
        h = new HostMask("5.*.7.8");
        assertTrue(h.matchesHost(InetAddress.getByName("5.6.7.8")));
        assertFalse(h.matchesHost(InetAddress.getByName("6.6.7.8")));
        h = new HostMask("9.10.*.12");
        assertTrue(h.matchesHost(InetAddress.getByName("9.10.11.12")));
        assertFalse(h.matchesHost(InetAddress.getByName("9.10.11.5")));
    }

    /** An IPv6 address with a fixed host name, so matching doesn't do a reverse DNS lookup. */
    private static InetAddress v6(String literal) throws Exception {
        return InetAddress.getByAddress("host.invalid", InetAddress.getByName(literal).getAddress());
    }

    @Test
    public void testMatchesIPv6ShortForm() throws Exception {
        assertTrue(new HostMask("*@::1").matchesHost(v6("::1")));
        assertTrue(new HostMask("*@2001:db8::1").matchesHost(v6("2001:db8:0:0:0:0:0:1")));
        assertTrue(new HostMask("*@2001:db8:1:2:*").matchesHost(v6("2001:db8:1:2::5")));
        assertFalse(new HostMask("*@2001:db8:1:2:*").matchesHost(v6("2001:db8:1:3::5")));
        assertFalse(new HostMask("*@2001:db8::1").matchesHost(v6("2001:db8::2")));
    }

    @Test
    public void testMatchesIPv6LongFormStillWorks() throws Exception {
        // Masks written in Java's full form, as shown in #19, keep working
        assertTrue(new HostMask("*@0:0:0:0:0:0:0:1").matchesHost(v6("::1")));
        // A prefix whose zero groups the short form compresses only matches the long form:
        // 2001:db8:0:0:1:0:0:5 is "2001:db8::1:0:0:5" in short form
        assertTrue(new HostMask("*@2001:db8:0:0:*").matchesHost(v6("2001:db8:0:0:1:0:0:5")));
    }

    @Test
    public void testIPv4MappedAndIPv4Unchanged() throws Exception {
        assertTrue(new HostMask("*@1.2.3.4").matchesHost(InetAddress.getByAddress("host.invalid", new byte[]{1, 2, 3, 4})));
    }

    @Test
    public void testMatchesRange() throws Exception {
        assertTrue(new HostMask("*@10.0.0.0/22").matchesHost(InetAddress.getByName("10.0.3.255")));
        assertFalse(new HostMask("*@10.0.0.0/22").matchesHost(InetAddress.getByName("10.0.4.0")));
        assertTrue(new HostMask("ident@2001:db8:1:200::/56").matchesHost(v6("2001:db8:1:2ff::5")));
        assertFalse(new HostMask("ident@2001:db8:1:200::/56").matchesHost(v6("2001:db8:1:300::5")));
    }

    @Test
    public void testInvalidRangeMatchesNothing() throws Exception {
        assertFalse(new HostMask("*@10.0.0.0/33").matchesHost(InetAddress.getByName("10.0.0.0")));
        assertFalse(new HostMask("*@*/0").matchesHost(InetAddress.getByName("10.0.0.0")));
    }

    @Test
    public void testHostNameMasks() throws Exception {
        assertTrue(new HostMask("*@*.example.com").matchesHost(
                InetAddress.getByAddress("a.example.com", new byte[]{1, 2, 3, 4})));
        assertFalse(new HostMask("*@*.example.com").matchesHost(v6("::1")));
    }

    @Test
    public void testMatchesIdent() throws PatternSyntaxException {
        HostMask h = new HostMask("*@1.1.1.1");
        assertTrue(h.matchesIdent(null));
        assertTrue(h.matchesIdent("anything"));
        h = new HostMask("anything@1.1.1.1");
        assertFalse(h.matchesIdent(null));
        assertTrue(h.matchesIdent("anything"));
        assertFalse(h.matchesIdent("nothing"));
    }

    @Test
    public void testEquals() {
        HostMask a = new HostMask("test@1.1.1.1");
        HostMask b = new HostMask("test@1.1.1.1");
        assertEquals(a, b);
        a = new HostMask("*@1.1.1.*");
        b = new HostMask("1.1.1.*");
        assertEquals(a, b);
        a = new HostMask("@1.1.1.*");
        assertEquals(a, b);
        a = new HostMask("notequal@4.2.3.4");
        assertFalse(a.equals(b));
    }

    @Test
    public void invalidMasksAreRefused() {
        HostMaskCollection masks = new HostMaskCollection();
        for (String mask : new String[]{"x@[.a.example", "[@127.0.0.*", "[z-a].example"}) {
            assertThrows(PatternSyntaxException.class, () -> masks.addMask(mask), mask);
        }
        assertTrue(masks.isEmpty());
        for (String mask : new String[]{"*@1.1.1.*", "user@[ab].example", "a(b)+{c}@host-1.example", "]@1.1.1.1"}) {
            assertDoesNotThrow(() -> masks.addMask(mask), mask);
        }
        assertEquals(4, masks.size());
    }

    @Test
    public void savedInvalidMasksMatchNothingAndDoNotBlockTheOthers() throws Exception {
        // the constructor and add() take any mask, as reading a user file does
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        HostMaskCollection masks = new HostMaskCollection(List.of("x@[.a.example", "[@127.0.0.*"));
        assertFalse(masks.check("", loopback));
        masks.addMask("*@127.0.0.1");
        assertTrue(masks.check("", loopback));

        try (ServerSocket server = new ServerSocket(0, 1, loopback);
             Socket socket = new Socket(loopback, server.getLocalPort())) {
            assertEquals(List.of(new HostMask("*@127.0.0.1")), masks.getMatchingMasks(socket));
        }
        assertTrue(masks.removeMask("x@[.a.example"));
    }
}
