package org.drftpd.master.commands.serverstatus;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The SITE STATUS network variables for the FTP and slave listeners.
 */
class ServerStatusNetworkTest {

    private static Properties ports() {
        Properties p = new Properties();
        p.setProperty("master.port", "2121");
        p.setProperty("master.bindport", "1099");
        return p;
    }

    @Test
    void ftpShowsBothListenerAddresses() throws Exception {
        Map<String, Object> env = ServerStatus.listenerEnv(ports(), true,
                InetAddress.getByName("203.0.113.10"), InetAddress.getByName("10.8.0.1"));
        assertEquals("203.0.113.10", env.get("net.bindip"));
        assertEquals("2121", env.get("net.port"));
        assertEquals("10.8.0.1", env.get("net.slavebindip"));
        assertEquals("1099", env.get("net.slaveport"));
    }

    @Test
    void allInterfacesIsShownAsAllInterfaces() {
        Map<String, Object> env = ServerStatus.listenerEnv(ports(), true, null, null);
        assertEquals("all interfaces", env.get("net.bindip"));
        assertEquals("all interfaces", env.get("net.slavebindip"));
    }

    @Test
    void ircGetsPortsButNoAddresses() throws Exception {
        Map<String, Object> env = ServerStatus.listenerEnv(ports(), false,
                InetAddress.getByName("203.0.113.10"), InetAddress.getByName("10.8.0.1"));
        assertFalse(env.containsKey("net.bindip"));
        assertFalse(env.containsKey("net.slavebindip"));
        assertEquals("2121", env.get("net.port"));
        assertEquals("1099", env.get("net.slaveport"));
    }

    @Test
    void missingPortsAreShownAsQuestionMarks() {
        Map<String, Object> env = ServerStatus.listenerEnv(new Properties(), false, null, null);
        assertEquals("?", env.get("net.port"));
        assertEquals("?", env.get("net.slaveport"));
    }
}
