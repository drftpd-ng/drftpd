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
package org.drftpd.slave.network;

import org.drftpd.common.network.PassiveConnection;
import org.drftpd.common.slave.Connection;
import org.drftpd.common.slave.TransferIndex;
import org.drftpd.common.util.PortRange;
import org.drftpd.slave.Slave;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TransferListenerExpiryTest {
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    /** A Slave that only records removeTransfer(); built without running the real constructor. */
    static class RecordingSlave extends Slave {
        final List<Transfer> removed = Collections.synchronizedList(new ArrayList<>());

        RecordingSlave() throws Exception {
            super(null);
        }

        static RecordingSlave create() throws Exception {
            Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) f.get(null);
            RecordingSlave slave = (RecordingSlave) unsafe.allocateInstance(RecordingSlave.class);
            Field removedField = RecordingSlave.class.getDeclaredField("removed");
            removedField.setAccessible(true);
            // final field, set through Unsafe as the constructor did not run
            unsafe.putObject(slave, unsafe.objectFieldOffset(removedField),
                    Collections.synchronizedList(new ArrayList<Transfer>()));
            return slave;
        }

        @Override
        public void removeTransfer(Transfer transfer) {
            removed.add(transfer);
        }
    }

    private static void assertPortFree(int port) throws IOException {
        try (ServerSocket reused = new ServerSocket(port, 1, LOOPBACK)) {
            assertEquals(port, reused.getLocalPort());
        }
    }

    @Test
    void unusedListenerExpiresReleasesThePortAndRemovesTheTransfer() throws Exception {
        RecordingSlave slave = RecordingSlave.create();
        PassiveConnection listener = new PassiveConnection(null, new PortRange(0), false, LOOPBACK);
        int port = listener.getLocalPort();
        Transfer transfer = new Transfer(listener, slave, new TransferIndex());

        transfer.expireUnusedListenerAfter(1, TimeUnit.MILLISECONDS);

        long deadline = System.currentTimeMillis() + 5000;
        while (slave.removed.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(List.of(transfer), slave.removed);
        assertPortFree(port);
        // a STOR/RETR that arrives afterwards fails cleanly and does not remove the transfer twice
        assertThrows(IOException.class, () -> transfer.sendFile("/late", 'I', 0, "*@*"));
        assertThrows(IOException.class, () -> transfer.receiveFile("/late", 'I', "f", 0, "*@*"));
        assertEquals(1, slave.removed.size());
    }

    @Test
    void unconfiguredSlaveSchedulesNoExpiry() throws Exception {
        RecordingSlave slave = RecordingSlave.create();
        assertEquals(0, slave.getPassiveListenerTimeoutSeconds());
        PassiveConnection listener = new PassiveConnection(null, new PortRange(0), false, LOOPBACK);
        Transfer transfer = new Transfer(listener, slave, new TransferIndex());

        // what BasicHandler.handleListen() does with an unconfigured slave
        transfer.expireUnusedListenerAfter(slave.getPassiveListenerTimeoutSeconds(), TimeUnit.SECONDS);
        transfer.expireUnusedListenerAfter(0, TimeUnit.SECONDS);

        Field expiry = Transfer.class.getDeclaredField("_listenerExpiry");
        expiry.setAccessible(true);
        assertNull(expiry.get(transfer));
        Thread.sleep(100);
        assertTrue(slave.removed.isEmpty());
        assertTrue(transfer.getLocalPort() > 0);
        transfer.abort("test cleanup");
    }

    @Test
    void normalPassiveSetupIsUnchangedUntilTheTimeoutElapses() throws Exception {
        RecordingSlave slave = RecordingSlave.create();
        PassiveConnection listener = new PassiveConnection(null, new PortRange(0), false, LOOPBACK);
        Transfer transfer = new Transfer(listener, slave, new TransferIndex());
        transfer.expireUnusedListenerAfter(1, TimeUnit.HOURS);

        // what handleListen() reports to the master
        assertTrue(transfer.getLocalPort() > 0);
        assertFalse(transfer.getTransferStatus().isFinished());
        assertEquals(Transfer.TRANSFER_UNKNOWN, transfer.getState());
        assertTrue(slave.removed.isEmpty());
        // the listener still accepts
        try (Socket client = new Socket(LOOPBACK, transfer.getLocalPort())) {
            assertTrue(client.isConnected());
        }
        transfer.abort("test cleanup");
    }

    @Test
    void abortOfAnUnusedListenerRemovesTheTransferOnce() throws Exception {
        RecordingSlave slave = RecordingSlave.create();
        PassiveConnection listener = new PassiveConnection(null, new PortRange(0), false, LOOPBACK);
        int port = listener.getLocalPort();
        Transfer transfer = new Transfer(listener, slave, new TransferIndex());
        transfer.expireUnusedListenerAfter(1, TimeUnit.HOURS);

        transfer.abort("client gone");
        transfer.abort("again");

        assertEquals(List.of(transfer), slave.removed);
        assertPortFree(port);
    }

    @Test
    void expiryDoesNotTouchATransferThatHasBegun() throws Exception {
        RecordingSlave slave = RecordingSlave.create();
        AtomicInteger aborts = new AtomicInteger();
        Connection connection = new Connection() {
            @Override
            public Socket connect(String[] cipherSuites, String[] sslProtocols, int bufferSize) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void abort() {
                aborts.incrementAndGet();
            }
        };
        Transfer transfer = new Transfer(connection, slave, new TransferIndex());
        transfer.expireUnusedListenerAfter(1, TimeUnit.DAYS);

        // the slave has no roots, so setup fails right after the transfer began
        assertThrows(RuntimeException.class, () -> transfer.sendFile("/file", 'I', 0, "*@*"));
        transfer.expireUnusedListener();

        assertEquals(0, aborts.get(), "a started transfer must not be aborted by the expiry");
        assertTrue(slave.removed.isEmpty());
    }
}
