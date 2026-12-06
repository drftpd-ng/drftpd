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
import org.drftpd.common.io.PhysicalFile;
import org.drftpd.slave.vfs.RootCollection;
import org.drftpd.slave.exceptions.FileExistsException;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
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

    /** Roots that answer getFile() from a fixed file (or "not found"); built without running the constructor. */
    static class FakeRoots extends RootCollection {
        private final File file;

        private FakeRoots(File file) throws IOException {
            super(null, List.of());
            this.file = file;
        }

        static FakeRoots create(File file) throws Exception {
            Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) f.get(null);
            FakeRoots roots = (FakeRoots) unsafe.allocateInstance(FakeRoots.class);
            Field fileField = FakeRoots.class.getDeclaredField("file");
            unsafe.putObject(roots, unsafe.objectFieldOffset(fileField), file);
            return roots;
        }

        @Override
        public PhysicalFile getFile(String path) throws FileNotFoundException {
            if (file == null) {
                throw new FileNotFoundException(path);
            }
            return new PhysicalFile(file);
        }
    }

    /** A slave whose roots are fake, so receiveFile()/sendFile() can fail the way they do for a real file. */
    static class RootedSlave extends RecordingSlave {
        private RootCollection roots;

        RootedSlave() throws Exception {
            super();
        }

        static RootedSlave create(File file) throws Exception {
            Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) f.get(null);
            RootedSlave slave = (RootedSlave) unsafe.allocateInstance(RootedSlave.class);
            Field removedField = RecordingSlave.class.getDeclaredField("removed");
            unsafe.putObject(slave, unsafe.objectFieldOffset(removedField),
                    Collections.synchronizedList(new ArrayList<Transfer>()));
            slave.roots = FakeRoots.create(file);
            return slave;
        }

        @Override
        public RootCollection getRoots() {
            return roots;
        }
    }

    @Test
    void receiveOfAnExistingFileReleasesTheListenerAndTheTransfer() throws Exception {
        File existing = File.createTempFile("drftpd-exists", ".bin");
        try {
            RootedSlave slave = RootedSlave.create(existing);
            PassiveConnection listener = new PassiveConnection(null, new PortRange(0), false, LOOPBACK);
            int port = listener.getLocalPort();
            Transfer transfer = new Transfer(listener, slave, new TransferIndex());
            transfer.expireUnusedListenerAfter(1, TimeUnit.HOURS);

            assertThrows(FileExistsException.class,
                    () -> transfer.receiveFile("/dir", 'I', "file", 0, "*@*"));

            assertPortFree(port);
            assertEquals(List.of(transfer), slave.removed);
        } finally {
            existing.delete();
        }
    }

    @Test
    void sendOfAMissingFileReleasesTheListenerAndTheTransfer() throws Exception {
        RootedSlave slave = RootedSlave.create(null);
        PassiveConnection listener = new PassiveConnection(null, new PortRange(0), false, LOOPBACK);
        int port = listener.getLocalPort();
        Transfer transfer = new Transfer(listener, slave, new TransferIndex());
        transfer.expireUnusedListenerAfter(1, TimeUnit.HOURS);

        assertThrows(FileNotFoundException.class, () -> transfer.sendFile("/ghost", 'I', 0, "*@*"));

        assertPortFree(port);
        assertEquals(List.of(transfer), slave.removed);
    }

    @Test
    void expiryDoesNotTouchATransferThatHasBegun() throws Exception {
        File file = File.createTempFile("drftpd-send", ".bin");
        CountDownLatch inAccept = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            RootedSlave slave = RootedSlave.create(file);
            AtomicInteger aborts = new AtomicInteger();
            Connection connection = new Connection() {
                @Override
                public Socket connect(String[] cipherSuites, String[] sslProtocols, int bufferSize)
                        throws IOException {
                    inAccept.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new IOException("no client");
                }

                @Override
                public void abort() {
                    aborts.incrementAndGet();
                }
            };
            Transfer transfer = new Transfer(connection, slave, new TransferIndex());
            transfer.expireUnusedListenerAfter(1, TimeUnit.DAYS);

            // the transfer has begun and waits for the client in accept()
            Thread sender = new Thread(() -> {
                try {
                    transfer.sendFile("/file", 'I', 0, "*@*");
                } catch (Exception expected) {
                    // accept() fails below
                }
            });
            sender.start();
            assertTrue(inAccept.await(10, TimeUnit.SECONDS));
            transfer.expireUnusedListener();

            assertEquals(0, aborts.get(), "a started transfer must not be aborted by the expiry");
            assertTrue(slave.removed.isEmpty());

            release.countDown();
            sender.join(10000);
            // once it fails before reaching transfer(), the listener is released and the transfer forgotten
            assertEquals(List.of(transfer), slave.removed);
            assertTrue(aborts.get() >= 1);
        } finally {
            release.countDown();
            file.delete();
        }
    }
}
