package org.drftpd.slave;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * bind.ip in slave.conf: a value that is set but cannot be resolved must stop the slave instead of
 * using every interface for the master link, the PASV listeners and the active connections.
 */
class SlaveBindIPTest {

    @Test
    void unresolvableBindIpStopsTheSlave() {
        Properties p = new Properties();
        p.setProperty("bind.ip", "no.such.host.invalid");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new Slave(p),
                "an invalid bind.ip must stop the slave");
        assertTrue(e.getMessage().contains("bind.ip='no.such.host.invalid'"), e.getMessage());
        assertTrue(e.getMessage().contains("slave.conf"), e.getMessage());
    }

    @Test
    void unsetBindIpMeansAllInterfaces() {
        assertNull(Slave.resolveBindIP(new Properties()));
    }

    @Test
    void emptyBindIpMeansAllInterfaces() {
        Properties p = new Properties();
        p.setProperty("bind.ip", "");
        assertNull(Slave.resolveBindIP(p));
        p.setProperty("bind.ip", "   ");
        assertNull(Slave.resolveBindIP(p));
    }

    @Test
    void validBindIpIsUsed() throws Exception {
        Properties p = new Properties();
        p.setProperty("bind.ip", "127.0.0.1");
        assertEquals(InetAddress.getByName("127.0.0.1"), Slave.resolveBindIP(p));
        p.setProperty("bind.ip", " ::1 ");
        assertEquals(InetAddress.getByName("::1"), Slave.resolveBindIP(p));
    }

    @Test
    void unresolvableBindIpIsRefusedByTheResolver() {
        Properties p = new Properties();
        p.setProperty("bind.ip", "no.such.host.invalid");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Slave.resolveBindIP(p));
        assertTrue(e.getMessage().contains("bind.ip='no.such.host.invalid'"), e.getMessage());
    }
}
