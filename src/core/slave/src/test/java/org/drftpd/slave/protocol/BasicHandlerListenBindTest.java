/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */
package org.drftpd.slave.protocol;

import org.drftpd.common.exceptions.AsyncResponseException;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.common.util.BindAddressList;
import org.drftpd.common.util.PortRange;
import org.drftpd.slave.Slave;
import org.drftpd.slave.network.AsyncResponseTransfer;
import org.drftpd.slave.network.Transfer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The address of a slave's passive listener: the family in the listen command picks it from bind.data.ip (RFC 0008
 * phase 3), a site with bind.ip only or a master that sends no family gets the first address as before.
 */
public class BasicHandlerListenBindTest {

    static class StubSlave extends Slave {
        // never run: the instance is made without calling a constructor (see newStubSlave)
        StubSlave() throws Exception {
            super(null);
        }

        BindAddressList _addresses;
        PortRange _ports;
        List<Transfer> _added;

        @Override
        public BindAddressList getDataBindIPs() {
            return _addresses;
        }

        @Override
        public PortRange getPortRange() {
            return _ports;
        }

        @Override
        public int getPassiveListenerTimeoutSeconds() {
            return 0;
        }

        @Override
        public void addTransfer(Transfer transfer) {
            _added.add(transfer);
        }

        @Override
        public void removeTransfer(Transfer transfer) {
            _added.remove(transfer);
        }
    }

    // the handler's constructor already asks for the slave, before its own fields are set
    private static StubSlave _slave;

    static class TestHandler extends BasicHandler {
        TestHandler() {
            super(null);
        }

        @Override
        public Slave getSlaveObject() {
            return _slave;
        }
    }

    private static StubSlave newStubSlave(BindAddressList addresses, PortRange ports) throws Exception {
        Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object unsafe = f.get(null);
        StubSlave slave = (StubSlave) unsafe.getClass().getMethod("allocateInstance", Class.class)
                .invoke(unsafe, StubSlave.class);
        slave._addresses = addresses;
        slave._ports = ports;
        slave._added = new ArrayList<>();
        return slave;
    }

    @AfterEach
    public void closeListeners() {
        if (_slave != null) {
            for (Transfer t : new ArrayList<>(_slave._added)) {
                t.abort("end of the test");
            }
            _slave = null;
        }
    }

    private static InetAddress ip(String literal) {
        return InetAddress.ofLiteral(literal);
    }

    /** What the slave uses for its data connections with these lines in slave.conf (null: unset). */
    private static BindAddressList dataBindIPs(String bindIP, String bindDataIP) {
        Properties p = new Properties();
        if (bindIP != null) {
            p.setProperty("bind.ip", bindIP);
        }
        if (bindDataIP != null) {
            p.setProperty("bind.data.ip", bindDataIP);
        }
        return BindAddressList.resolveRole(p, "bind.data.ip", "slave.conf",
                BindAddressList.resolve(p, "bind.ip", "slave.conf"));
    }

    private static AsyncResponse listen(String args) {
        return new TestHandler().handleListen(new AsyncCommandArgument("0a", "listen", args));
    }

    private static int portOf(AsyncResponse response) {
        return assertInstanceOf(AsyncResponseTransfer.class, response).getConnectInfo().getPort();
    }

    private static boolean canConnect(String address, int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip(address), port), 2000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean hasIpv6Loopback() {
        try (ServerSocket s = new ServerSocket()) {
            s.bind(new InetSocketAddress(ip("::1"), 0));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // ---- as before ----

    @Test
    public void bindIPAloneIsUsedWhateverTheFamily() throws Exception {
        for (String family : new String[]{null, "1", "2"}) {
            assertNull(BasicHandler.passiveBindIP(dataBindIPs(null, null), family));
            assertEquals(ip("127.0.0.1"), BasicHandler.passiveBindIP(dataBindIPs("127.0.0.1", null), family));
            assertEquals(ip("::1"), BasicHandler.passiveBindIP(dataBindIPs("::1", null), family));
        }
    }

    @Test
    public void aMasterThatSendsNoFamilyGetsTheFirstAddress() throws Exception {
        assertEquals(ip("127.0.0.1"), BasicHandler.passiveBindIP(dataBindIPs(null, "127.0.0.1, ::1"), null));
        assertEquals(ip("::1"), BasicHandler.passiveBindIP(dataBindIPs("::1, 127.0.0.1", null), null));
        assertEquals(ip("::1"), BasicHandler.passiveBindIP(dataBindIPs("127.0.0.1", "::1"), null));

        _slave = newStubSlave(dataBindIPs(null, "127.0.0.1, ::1"), new PortRange(0));
        assertTrue(canConnect("127.0.0.1", portOf(listen("false:false"))));
    }

    // ---- the family picks the address ----

    @Test
    public void theFamilyPicksTheFirstAddressOfThatFamily() throws Exception {
        for (BindAddressList l : List.of(dataBindIPs(null, "127.0.0.1, 127.0.0.2, ::1"),
                dataBindIPs("::1, 127.0.0.1, 127.0.0.2", null))) {
            assertEquals(ip("127.0.0.1"), BasicHandler.passiveBindIP(l, "1"));
            assertEquals(ip("::1"), BasicHandler.passiveBindIP(l, "2"));
        }
        // '*' is all interfaces for both, even with bind.ip set
        assertNull(BasicHandler.passiveBindIP(dataBindIPs("127.0.0.1", "*"), "1"));
        assertNull(BasicHandler.passiveBindIP(dataBindIPs("127.0.0.1", "*"), "2"));
    }

    @Test
    public void theListenerAnswersOnTheAddressOfTheFamilyOnly() throws Exception {
        assumeTrue(hasIpv6Loopback(), "no IPv6 loopback on this host");
        _slave = newStubSlave(dataBindIPs(null, "127.0.0.1, ::1"), new PortRange(0));

        int v6 = portOf(listen("false:false:2"));
        assertFalse(canConnect("127.0.0.1", v6));
        assertTrue(canConnect("::1", v6));

        int v4 = portOf(listen("false:false:1"));
        assertFalse(canConnect("::1", v4));
        assertTrue(canConnect("127.0.0.1", v4));
    }

    @Test
    public void noAddressOfTheFamilyIsRefused() {
        for (BindAddressList v4 : List.of(dataBindIPs(null, "127.0.0.1"), dataBindIPs("127.0.0.1, 127.0.0.2", null))) {
            IOException e = assertThrows(IOException.class, () -> BasicHandler.passiveBindIP(v4, "2"));
            assertEquals("No local IPv6 address for this connection", e.getMessage());
        }
        IOException e = assertThrows(IOException.class,
                () -> BasicHandler.passiveBindIP(dataBindIPs("127.0.0.1", "::1"), "1"));
        assertEquals("No local IPv4 address for this connection", e.getMessage());
        assertThrows(IOException.class, () -> BasicHandler.passiveBindIP(dataBindIPs(null, "127.0.0.1"), "3"));
    }

    @Test
    public void aRefusedListenTakesNoPortAndIsAnIOException() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket()) {
            s.bind(new InetSocketAddress(ip("127.0.0.1"), 0));
            port = s.getLocalPort();
        }
        // a range of one port: a listener left behind by a refusal would leave none
        _slave = newStubSlave(dataBindIPs(null, "127.0.0.1"), new PortRange(port, port, 0));
        for (int i = 0; i < 5; i++) {
            AsyncResponseException refused = assertInstanceOf(AsyncResponseException.class, listen("false:false:2"));
            // anything but an IOException would make the master set the slave offline
            assertInstanceOf(IOException.class, refused.getThrowable());
        }
        assertTrue(_slave._added.isEmpty());

        assertEquals(port, portOf(listen("false:false:1")));
        // the range is used up now, and free again when the master drops the transfer
        assertInstanceOf(AsyncResponseException.class, listen("false:false:1"));
        _slave._added.get(0).abort("dropped by the master");
        assertEquals(port, portOf(listen("false:false:1")));
    }
}
