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

    /** An address with a fixed host name: a mask that doesn't match the address asks for the name (reverse DNS). */
    private static InetAddress ip(String literal) throws Exception {
        return InetAddress.getByAddress("host.invalid", InetAddress.getByName(literal).getAddress());
    }

    @Test
    public void testMatchesHost() throws Exception {
        HostMask h = new HostMask("*@1.1.1.1");
        assertTrue(h.matchesHost(ip("1.1.1.1")));
        assertFalse(h.matchesHost(ip("1.1.1.2")));
        h = new HostMask("1.*.*.*");
        assertTrue(h.matchesHost(ip("1.2.3.4")));
        assertFalse(h.matchesHost(ip("2.2.3.4")));
        h = new HostMask("5.*.7.8");
        assertTrue(h.matchesHost(ip("5.6.7.8")));
        assertFalse(h.matchesHost(ip("6.6.7.8")));
        h = new HostMask("9.10.*.12");
        assertTrue(h.matchesHost(ip("9.10.11.12")));
        assertFalse(h.matchesHost(ip("9.10.11.5")));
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
