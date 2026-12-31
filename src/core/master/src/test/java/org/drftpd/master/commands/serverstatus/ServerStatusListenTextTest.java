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
package org.drftpd.master.commands.serverstatus;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * How SITE STATUS NETWORK shows a listener address.
 */
class ServerStatusListenTextTest {

    @Test
    void unsetAddressIsAllInterfaces() {
        assertEquals("all interfaces", ServerStatus.bindAddressText(null));
        assertEquals("all interfaces, port 2121", ServerStatus.listenText(null, "2121"));
    }

    @Test
    void ipv4AddressKeepsTheAddressPortFormat() throws Exception {
        InetAddress a = InetAddress.getByName("192.0.2.10");
        assertEquals("192.0.2.10", ServerStatus.bindAddressText(a));
        assertEquals("192.0.2.10:2121", ServerStatus.listenText(a, "2121"));
    }

    @Test
    void ipv6AddressIsBracketedBeforeThePort() throws Exception {
        InetAddress a = InetAddress.getByName("2001:db8::10");
        assertEquals("2001:db8::10", ServerStatus.bindAddressText(a));
        assertEquals("[2001:db8::10]:2121", ServerStatus.listenText(a, "2121"));
    }

    @Test
    void ipv4MappedAddressIsShownAsIpv4() throws Exception {
        InetAddress a = InetAddress.getByName("::ffff:192.0.2.10");
        assertEquals("192.0.2.10:2121", ServerStatus.listenText(a, "2121"));
    }
}
