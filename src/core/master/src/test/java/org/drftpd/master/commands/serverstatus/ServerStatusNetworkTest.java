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

import org.drftpd.common.util.BindAddressList;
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
    void listsShowEveryAddress() throws Exception {
        Map<String, Object> env = ServerStatus.listenerEnv(ports(), true,
                BindAddressList.of("master.ip", InetAddress.getByName("127.0.0.1"), InetAddress.getByName("::1")),
                BindAddressList.of("master.slave.ip", InetAddress.getByName("10.8.0.1"),
                        InetAddress.getByName("fd00::1")),
                BindAddressList.of("master.data.ip", InetAddress.getByName("203.0.113.10"),
                        InetAddress.getByName("2001:db8::10")));
        assertEquals("127.0.0.1, ::1", env.get("net.bindip"));
        assertEquals("127.0.0.1:2121, [::1]:2121", env.get("net.listen"));
        assertEquals("10.8.0.1, fd00::1", env.get("net.slavebindip"));
        assertEquals("10.8.0.1:1099, [fd00::1]:1099", env.get("net.slavelisten"));
        assertEquals("203.0.113.10, 2001:db8::10", env.get("net.databindip"));
    }

    @Test
    void oneAddressListsGiveTheSameStringsAsBefore() throws Exception {
        Map<String, Object> before = ServerStatus.listenerEnv(ports(), true,
                InetAddress.getByName("203.0.113.10"), InetAddress.getByName("fd00::1"));
        Map<String, Object> now = ServerStatus.listenerEnv(ports(), true,
                BindAddressList.of("master.ip", InetAddress.getByName("203.0.113.10")),
                BindAddressList.of("master.slave.ip", InetAddress.getByName("fd00::1")), null);
        assertEquals(before, now);
        Map<String, Object> all = ServerStatus.listenerEnv(ports(), true, BindAddressList.allInterfaces(),
                BindAddressList.allInterfaces(), BindAddressList.allInterfaces());
        assertEquals("all interfaces, port 2121", all.get("net.listen"));
        assertEquals("all interfaces", all.get("net.databindip"));
    }

    @Test
    void ircGetsNoDataAddresses() throws Exception {
        Map<String, Object> env = ServerStatus.listenerEnv(ports(), false, BindAddressList.allInterfaces(),
                BindAddressList.allInterfaces(), BindAddressList.of("master.data.ip", InetAddress.getByName("10.0.0.1")));
        assertFalse(env.containsKey("net.databindip"));
        assertFalse(env.containsKey("net.bindip"));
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
