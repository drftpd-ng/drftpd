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
        assertEquals("203.0.113.10:2121", env.get("net.listen"));
        assertEquals("10.8.0.1:1099", env.get("net.slavelisten"));
    }

    @Test
    void singleAddressStringsAreKeptExactly() throws Exception {
        // characterization: the strings of one address per listener, as shown before lists existed
        Map<String, Object> env = ServerStatus.listenerEnv(ports(), true,
                InetAddress.getByName("127.0.0.1"), InetAddress.getByName("::1"));
        assertEquals("127.0.0.1", env.get("net.bindip"));
        assertEquals("::1", env.get("net.slavebindip"));
        assertEquals("127.0.0.1:2121", env.get("net.listen"));
        assertEquals("[::1]:1099", env.get("net.slavelisten"));
    }

    @Test
    void ipv6ListenersAreBracketed() throws Exception {
        Map<String, Object> env = ServerStatus.listenerEnv(ports(), true,
                InetAddress.getByName("2001:db8::10"), InetAddress.getByName("fd00::1"));
        assertEquals("[2001:db8::10]:2121", env.get("net.listen"));
        assertEquals("[fd00::1]:1099", env.get("net.slavelisten"));
    }

    @Test
    void allInterfacesIsShownAsAllInterfaces() {
        Map<String, Object> env = ServerStatus.listenerEnv(ports(), true, null, null);
        assertEquals("all interfaces", env.get("net.bindip"));
        assertEquals("all interfaces", env.get("net.slavebindip"));
        assertEquals("all interfaces, port 2121", env.get("net.listen"));
        assertEquals("all interfaces, port 1099", env.get("net.slavelisten"));
    }

    @Test
    void ircGetsPortsButNoAddresses() throws Exception {
        Map<String, Object> env = ServerStatus.listenerEnv(ports(), false,
                InetAddress.getByName("203.0.113.10"), InetAddress.getByName("10.8.0.1"));
        assertFalse(env.containsKey("net.bindip"));
        assertFalse(env.containsKey("net.slavebindip"));
        assertFalse(env.containsKey("net.listen"));
        assertFalse(env.containsKey("net.slavelisten"));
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
