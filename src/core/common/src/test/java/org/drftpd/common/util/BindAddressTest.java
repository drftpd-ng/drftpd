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
}
