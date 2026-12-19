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
        assertEquals("2001:db8:0:0:0:0:0:10", ServerStatus.bindAddressText(a));
        assertEquals("[2001:db8:0:0:0:0:0:10]:2121", ServerStatus.listenText(a, "2121"));
    }

    @Test
    void ipv4MappedAddressIsShownAsIpv4() throws Exception {
        InetAddress a = InetAddress.getByName("::ffff:192.0.2.10");
        assertEquals("192.0.2.10:2121", ServerStatus.listenText(a, "2121"));
    }
}
