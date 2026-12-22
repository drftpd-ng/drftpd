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

import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.common.util.BindAddressList;
import org.drftpd.slave.Slave;
import org.drftpd.slave.network.ActiveConnection;
import org.drftpd.slave.network.AsyncResponseTransfer;
import org.drftpd.slave.network.Transfer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A client address of a family that bind.data.ip doesn't have (EPRT with an IPv6 address on an IPv4 slave) fails
 * that transfer only. Answered with an exception, the master would set the whole slave offline.
 */
public class BasicHandlerConnectBindTest {

    /** A slave bound to 127.0.0.1 that keeps the transfer it was given. */
    static class StubSlave extends Slave {
        // never run: the instance is made without calling a constructor (see newStubSlave)
        StubSlave() throws Exception {
            super(null);
        }

        Transfer added;

        @Override
        public BindAddressList getDataBindIPs() {
            return BindAddressList.of("bind.data.ip", InetAddress.getLoopbackAddress());
        }

        @Override
        public void addTransfer(Transfer transfer) {
            added = transfer;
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

    private static StubSlave newStubSlave() throws Exception {
        Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object unsafe = f.get(null);
        return (StubSlave) unsafe.getClass().getMethod("allocateInstance", Class.class)
                .invoke(unsafe, StubSlave.class);
    }

    @Test
    public void testConnectOfAnotherFamilyIsNotAnErrorOfTheSlave() throws Exception {
        _slave = newStubSlave();

        AsyncResponse response = new TestHandler().handleConnect(new AsyncCommandArgument("0a", "connect",
                new String[]{"2001:db8::1:5000", "false", "false"}));

        assertInstanceOf(AsyncResponseTransfer.class, response);
        assertNotNull(_slave.added);
    }

    @Test
    public void testConnectionOfAnotherFamilyFailsWithoutNamingTheAddresses() throws Exception {
        BindAddressList v4 = BindAddressList.of("bind.data.ip", InetAddress.getByName("127.0.0.1"));
        ActiveConnection connection = new ActiveConnection(null,
                new InetSocketAddress(InetAddress.getByName("2001:db8::1"), 5000), false, v4);

        IOException e = assertThrows(IOException.class, () -> connection.connect(null, null, 0));

        // the master repeats this text to the FTP client
        assertEquals("No local IPv6 address for this connection", e.getMessage());
    }
}
