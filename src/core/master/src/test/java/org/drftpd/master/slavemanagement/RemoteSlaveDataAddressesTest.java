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
package org.drftpd.master.slavemanagement;

import org.drftpd.common.network.InetAddressUtils;
import org.drftpd.common.protocol.HandshakeWrapper;
import org.drftpd.common.protocol.ProtocolException;
import org.drftpd.common.slave.ConnectInfo;
import org.drftpd.common.slave.TransferIndex;
import org.drftpd.common.slave.TransferStatus;
import org.drftpd.master.network.RemoteTransfer;
import org.drftpd.master.protocol.MasterProtocolCentral;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.Socket;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The address clients are given for a slave without pasv_addr: the bind.data.ip addresses the slave sent in its
 * handshake, else the address it connected from (RFC 0008 phase 2, open question 6).
 */
public class RemoteSlaveDataAddressesTest {

    /** A connected slave: the socket only knows where the slave connected from. */
    private static class ConnectedSlave extends RemoteSlave {
        private byte[] _handshake;

        ConnectedSlave(String connectedFrom) throws Exception {
            super("slave1");
            InetAddress from = InetAddressUtils.parseLiteral(connectedFrom);
            Field socket = RemoteSlave.class.getDeclaredField("_socket");
            socket.setAccessible(true);
            socket.set(this, new Socket() {
                @Override
                public InetAddress getInetAddress() {
                    return from;
                }

                @Override
                public boolean isConnected() {
                    return true;
                }
            });
            Field remoteAddress = RemoteSlave.class.getDeclaredField("_remoteAddress");
            remoteAddress.setAccessible(true);
            remoteAddress.set(this, from.getHostAddress());
        }

        @Override
        public void commit() {
        }

        @Override
        public ObjectOutputStream getOutputStream() {
            try {
                return new ObjectOutputStream(new ByteArrayOutputStream());
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        @Override
        public ObjectInputStream getInputStream() {
            try {
                return new ObjectInputStream(new ByteArrayInputStream(_handshake));
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    }

    private static ConnectedSlave slave(String connectedFrom, String dataAddresses) throws Exception {
        ConnectedSlave slave = new ConnectedSlave(connectedFrom);
        slave.setReportedDataAddresses(dataAddresses);
        return slave;
    }

    private static String text(InetAddress address) {
        return address == null ? null : InetAddressUtils.toShortString(address);
    }

    /** Checks the one address (jobs, SITE SLAVE), then the IPv4 and IPv6 ones for PASV and EPSV. */
    private static void assertGiven(RemoteSlave slave, String one, String v4, String v6) throws Exception {
        assertEquals(one, text(InetAddressUtils.parseLiteral(slave.getPASVIP())));
        PassiveAddresses given = slave.getPassiveAddresses();
        assertEquals(v4, text(given.forFamily(InetAddressUtils.AF_INET)), "IPv4");
        assertEquals(v6, text(given.forFamily(InetAddressUtils.AF_INET6)), "IPv6");
    }

    // ---- as before

    @Test
    void aSlaveThatSendsNothingIsGivenWhereItConnectedFrom() throws Exception {
        assertGiven(slave("10.8.0.2", null), "10.8.0.2", "10.8.0.2", null);
        assertGiven(slave("203.0.113.5", ""), "203.0.113.5", "203.0.113.5", null);
        assertGiven(slave("2001:db8::5", null), "2001:db8::5", null, "2001:db8::5");
        assertEquals("address the slave connected from", slave("10.8.0.2", null).getPassiveAddressSource());
    }

    @Test
    void pasvAddrAlwaysWins() throws Exception {
        RemoteSlave slave = slave("10.8.0.2", "198.51.100.20,2001:db8::20");
        slave.setProperty("pasv_addr", "192.0.2.1");
        // for both families: pasv_addr alone means that IPv6 clients get it too, as before
        assertGiven(slave, "192.0.2.1", "192.0.2.1", null);
        assertEquals("pasv_addr", slave.getPassiveAddressSource());
        slave.removeProperty("pasv_addr");
        assertGiven(slave, "198.51.100.20", "198.51.100.20", "2001:db8::20");
        assertEquals("bind.data.ip of the slave", slave.getPassiveAddressSource());
    }

    // ---- the new default

    @Test
    void aSlaveOnAVpnIsGivenItsPublicAddress() throws Exception {
        for (String vpn : new String[]{"10.8.0.2", "192.168.1.2", "100.64.0.2", "169.254.1.2", "127.0.0.1"}) {
            assertGiven(slave(vpn, "198.51.100.20"), "198.51.100.20", "198.51.100.20", null);
        }
        assertGiven(slave("fd00::2", "2001:db8::20"), "2001:db8::20", null, "2001:db8::20");
        assertGiven(slave("fe80::2", "2001:db8::20"), "2001:db8::20", null, "2001:db8::20");
    }

    @Test
    void aPublicAddressIsUsedForASlaveWithAnotherPublicAddress() throws Exception {
        assertGiven(slave("203.0.113.5", "198.51.100.20"), "198.51.100.20", "198.51.100.20", null);
    }

    @Test
    void aSlaveBehindNatKeepsTheAddressItConnectedFrom() throws Exception {
        for (String data : new String[]{"192.168.1.5", "10.0.0.5", "172.16.0.5", "100.64.0.5", "169.254.0.5", "127.0.0.1"}) {
            RemoteSlave slave = slave("203.0.113.5", data);
            assertGiven(slave, "203.0.113.5", "203.0.113.5", null);
            assertEquals("address the slave connected from", slave.getPassiveAddressSource());
        }
        for (String data : new String[]{"fd00::5", "fc00::5", "fe80::5", "::1"}) {
            assertGiven(slave("2001:db8::5", data), "2001:db8::5", null, "2001:db8::5");
        }
        // the slave connected over the other family
        assertGiven(slave("203.0.113.5", "fd00::5"), "203.0.113.5", "203.0.113.5", null);
        assertGiven(slave("2001:db8::5", "192.168.1.5"), "2001:db8::5", null, "2001:db8::5");
    }

    @Test
    void natIsDecidedForEachFamily() throws Exception {
        // IPv4 behind a NAT, IPv6 public: the usual home connection. Transfers between slaves stay on IPv4, as before
        assertGiven(slave("203.0.113.5", "192.168.1.5,2001:db8::20"), "203.0.113.5", "203.0.113.5", "2001:db8::20");
        assertGiven(slave("2001:db8::5", "fd00::5,198.51.100.20"), "2001:db8::5", "198.51.100.20", "2001:db8::5");
        assertGiven(slave("2001:db8::5", "192.168.1.5,2001:db8::20"), "2001:db8::20", null, "2001:db8::20");
        assertGiven(slave("203.0.113.5", "198.51.100.20,fd00::5"), "198.51.100.20", "198.51.100.20", null);
    }

    @Test
    void bothPrivateUsesBindDataIp() throws Exception {
        assertGiven(slave("10.8.0.2", "192.168.1.5"), "192.168.1.5", "192.168.1.5", null);
        assertGiven(slave("127.0.0.1", "127.0.0.2,::1"), "127.0.0.2", "127.0.0.2", "::1");
    }

    @Test
    void aLoopbackAddressIsOnlyForASlaveOnTheSameHost() throws Exception {
        assertGiven(slave("192.168.1.5", "127.0.0.1"), "192.168.1.5", "192.168.1.5", null);
        assertGiven(slave("fd00::5", "::1"), "fd00::5", null, "fd00::5");
    }

    @Test
    void theFirstAddressOfEachFamilyIsUsedAsByTheListener() throws Exception {
        assertGiven(slave("10.8.0.2", "2001:db8::20,2001:db8::21,198.51.100.20,198.51.100.21"),
                "198.51.100.20", "198.51.100.20", "2001:db8::20");
        // the slave listens on 192.168.1.5: 198.51.100.20 must not be announced
        assertGiven(slave("203.0.113.5", "192.168.1.5,198.51.100.20"), "203.0.113.5", "203.0.113.5", null);
    }

    @Test
    void aFamilyThatIsNotInBindDataIp() throws Exception {
        // IPv4 keeps the connection address: PASV asks the slave, which refuses, and tries another one, as before
        assertGiven(slave("10.8.0.2", "2001:db8::20"), "2001:db8::20", "10.8.0.2", "2001:db8::20");
        // the slave can't listen on IPv6: IPv6 clients get the IPv4 address
        assertGiven(slave("fd00::2", "198.51.100.20"), "198.51.100.20", "198.51.100.20", null);
    }

    @Test
    void pasvAddr6IsTheIpv6Address() throws Exception {
        RemoteSlave slave = slave("10.8.0.2", "198.51.100.20,2001:db8::20");
        slave.setProperty(PassiveAddresses.PASV_ADDR6, "2001:db8::99");
        assertGiven(slave, "198.51.100.20", "198.51.100.20", "2001:db8::99");
        slave = slave("10.8.0.2", "2001:db8::20");
        slave.setProperty(PassiveAddresses.PASV_ADDR6, "2001:db8::99");
        assertGiven(slave, "10.8.0.2", "10.8.0.2", "2001:db8::99");
    }

    @Test
    void transfersBetweenSlavesUseItToo() throws Exception {
        TransferIndex ti = new TransferIndex(1);
        RemoteTransfer transfer = new RemoteTransfer(
                new ConnectInfo(5000, ti, new TransferStatus(0, 0, 0, false, ti)), slave("10.8.0.2", "198.51.100.20"));
        assertEquals("198.51.100.20", transfer.getAddress().getAddress().getHostAddress());
        assertEquals(5000, transfer.getAddress().getPort());
    }

    // ---- what a slave may send

    @Test
    void anythingButAShortListOfAddressesIsRefused() throws Exception {
        for (String bad : new String[]{"slave.example.com", "localhost", "198.51.100.20,", ",", " ", "198.51.100.20, 198.51.100.21",
                "198.51.100.20,evil.example.com", "198.51.100.256", "1.2.3", "3325256724", "*", "0.0.0.0", "0.1.2.3", "::",
                "224.0.0.1", "255.255.255.255", "ff02::1", "::198.51.100.20", "fe80::1%eth0", "[2001:db8::1]", ":", "2001:db8::1::2",
                "198.51.100.20\r\n200 fake", "198.51.100.20;198.51.100.21", "\u0661.2.3.4",
                "1".repeat(HandshakeWrapper.MAX_DATA_ADDRESSES_LENGTH + 1),
                String.join(",", Collections.nCopies(HandshakeWrapper.MAX_DATA_ADDRESSES + 1, "8.8.8.8"))}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> SlaveDataAddresses.parse(bad), bad);
            if (bad.length() > 1) {
                assertFalse(e.getMessage().contains(bad), "the text of the slave is not repeated: " + e.getMessage());
            }
            // everything is ignored, so the default stays as before
            RemoteSlave slave = slave("10.8.0.2", bad);
            assertGiven(slave, "10.8.0.2", "10.8.0.2", null);
            assertNull(slave.getDataAddresses());
        }
    }

    @Test
    void theLongestListAnHonestSlaveSendsIsAccepted() {
        String longest = "2001:db8:1111:2222:3333:4444:5555:6666";
        SlaveDataAddresses data = SlaveDataAddresses.parse(
                String.join(",", Collections.nCopies(HandshakeWrapper.MAX_DATA_ADDRESSES, longest)));
        assertTrue(data.toText().startsWith(longest + ", " + longest));
    }

    // ---- handshake

    private static void handshake(ConnectedSlave slave, String dataAddresses, boolean ok) throws Exception {
        HandshakeWrapper hw = new HandshakeWrapper();
        hw.setPluginStatus(ok);
        if (!ok) {
            hw.setException(new ProtocolException("missing"));
        }
        hw.setDataAddresses(dataAddresses);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(hw);
        }
        slave._handshake = bytes.toByteArray();
        new MasterProtocolCentral().handshakeWithSlave(slave);
    }

    @Test
    void theHandshakeSetsAndClearsTheAddresses() throws Exception {
        ConnectedSlave slave = new ConnectedSlave("10.8.0.2");
        handshake(slave, "198.51.100.20,2001:db8::20", true);
        assertGiven(slave, "198.51.100.20", "198.51.100.20", "2001:db8::20");
        assertEquals("198.51.100.20, 2001:db8::20", slave.getDataAddresses().toText());
        // reconnected without bind.data.ip
        handshake(slave, null, true);
        assertGiven(slave, "10.8.0.2", "10.8.0.2", null);
        assertThrows(ProtocolException.class, () -> handshake(slave, "198.51.100.20", false));
        assertNull(slave.getDataAddresses());
    }

    // ---- log

    private static List<String> warnings(String from, String data, String pasvAddr6) {
        return SlaveDataAddresses.parse(data).warnings("slave1", InetAddressUtils.parseLiteral(from), pasvAddr6);
    }

    private static List<String> notUsed(String from, String data) {
        return SlaveDataAddresses.parse(data).notUsed("slave1", InetAddressUtils.parseLiteral(from), null);
    }

    @Test
    void noWarningWhenClientsAreGivenPublicAddresses() {
        assertEquals(List.of(), warnings("10.8.0.2", "198.51.100.20,2001:db8::20", null));
        assertEquals(List.of(), warnings("203.0.113.5", "192.168.1.5", null));
        assertEquals(List.of(), notUsed("10.8.0.2", "198.51.100.20,2001:db8::20"));
    }

    @Test
    void aPrivateAddressOfBindDataIpGivesTheWarning() {
        List<String> both = warnings("10.8.0.2", "192.168.1.5,fd00::5", null);
        assertEquals(2, both.size(), both.toString());
        assertTrue(both.get(0).contains("bind.data.ip, 192.168.1.5,"), both.get(0));
        assertTrue(both.get(0).contains("SITE SLAVE slave1 SET pasv_addr <address>"), both.get(0));
        assertTrue(both.get(1).contains("SITE SLAVE slave1 SET pasv_addr6 <address>"), both.get(1));
        assertEquals(1, warnings("10.8.0.2", "192.168.1.5,fd00::5", "2001:db8::99").size());
        // the connection address is still given for IPv4
        List<String> v4 = warnings("10.8.0.2", "2001:db8::20", null);
        assertEquals(1, v4.size(), v4.toString());
        assertTrue(v4.get(0).contains("the address it connected from, 10.8.0.2"), v4.get(0));
    }

    @Test
    void anAddressThatIsNotUsedIsLogged() {
        List<String> nat = notUsed("203.0.113.5", "192.168.1.5,2001:db8::20");
        assertEquals(1, nat.size(), nat.toString());
        assertTrue(nat.get(0).contains("192.168.1.5") && nat.get(0).contains("203.0.113.5"), nat.get(0));
        assertEquals(1, notUsed("192.168.1.5", "127.0.0.1").size());
    }
}
