/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 3
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.master.commands.login;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The address of the client in the IDNT command of a bouncer: ident@ip:dns. */
class IdntAddressTest {

    @Test
    void ipv4AndHostNamesAsBefore() {
        assertEquals("192.0.2.1", LoginHandler.idntAddress("192.0.2.1:host.example.com"));
        assertEquals("192.0.2.1", LoginHandler.idntAddress("192.0.2.1:192.0.2.1"));
        assertEquals("192.0.2.1", LoginHandler.idntAddress("192.0.2.1:"));
        assertEquals("host.example.com", LoginHandler.idntAddress("host.example.com:host.example.com"));
        assertEquals("localhost", LoginHandler.idntAddress("localhost:localhost"));
        assertEquals("192.0.2.1", LoginHandler.idntAddress("192.0.2.1:2001:db8::1"));
    }

    @Test
    void ipv6WithHostName() {
        assertEquals("2001:db8::1", LoginHandler.idntAddress("2001:db8::1:host.example.com"));
        assertEquals("2001:db8:0:0:0:0:0:1", LoginHandler.idntAddress("2001:db8:0:0:0:0:0:1:host.example.com"));
        assertEquals("::1", LoginHandler.idntAddress("::1:localhost"));
        assertEquals("2001:db8::1", LoginHandler.idntAddress("2001:db8::1:"));
        assertEquals("2001:db8::", LoginHandler.idntAddress("2001:db8:::host.example.com"));
    }

    @Test
    void ipv6Twice() {
        assertEquals("2001:db8::1", LoginHandler.idntAddress("2001:db8::1:2001:db8::1"));
        assertEquals("::1", LoginHandler.idntAddress("::1:::1"));
        assertEquals("2001:db8:0:0:0:0:0:1", LoginHandler.idntAddress("2001:db8:0:0:0:0:0:1:2001:db8:0:0:0:0:0:1"));
    }

    @Test
    void ipv6InBrackets() {
        assertEquals("2001:db8::1", LoginHandler.idntAddress("[2001:db8::1]:host.example.com"));
        assertEquals("2001:db8::1", LoginHandler.idntAddress("[2001:db8::1]:2001:db8::1"));
        assertEquals("2001:db8::1", LoginHandler.idntAddress("[2001:db8::1]:[2001:db8::1]"));
        assertNull(LoginHandler.idntAddress("[2001:db8::1]"));
        assertNull(LoginHandler.idntAddress("[192.0.2.1]:host.example.com"));
        assertNull(LoginHandler.idntAddress("[[::1]]:host.example.com"));
    }

    @Test
    void noAddress() {
        assertNull(LoginHandler.idntAddress(""));
        assertNull(LoginHandler.idntAddress("192.0.2.1"));
        // an empty address would be the loopback address
        assertNull(LoginHandler.idntAddress(":host.example.com"));
        // neither is the start of a broken IPv6 address an IPv4 address
        assertNull(LoginHandler.idntAddress("2001:db8::zz:host.example.com"));
        assertNull(LoginHandler.idntAddress("2001:db8:1:host.example.com"));
    }
}
