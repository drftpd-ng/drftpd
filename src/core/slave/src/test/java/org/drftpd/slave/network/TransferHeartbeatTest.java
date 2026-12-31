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

import org.drftpd.common.network.AsyncResponse;
import org.drftpd.common.slave.Connection;
import org.drftpd.common.slave.TransferIndex;
import org.drftpd.common.slave.TransferStatus;
import org.drftpd.slave.Slave;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A client which stops taking a download: the slave keeps telling the master how far it got. */
class TransferHeartbeatTest {

    private static final List<TransferStatus> REPORTS = new CopyOnWriteArrayList<>();

    static class ReportingSlave extends Slave {
        ReportingSlave() throws Exception {
            super(null);
        }

        static ReportingSlave create() throws Exception {
            Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (ReportingSlave) ((sun.misc.Unsafe) f.get(null)).allocateInstance(ReportingSlave.class);
        }

        @Override
        public synchronized void sendResponse(AsyncResponse response) {
            if (response instanceof AsyncResponseTransferStatus status) {
                REPORTS.add(status.getTransferStatus());
            }
        }

        @Override
        public void removeTransfer(Transfer transfer) {
        }
    }

    private static void set(Transfer transfer, String name, Object value) throws Exception {
        Field field = Transfer.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(transfer, value);
    }

    @Test
    void aBlockedWriteIsReportedWithTheBytesWhichWentOut() throws Exception {
        CountDownLatch client = new CountDownLatch(1);
        Transfer transfer = new Transfer(new Connection() {
            @Override
            public java.net.Socket connect(String[] cipherSuites, String[] sslProtocols, int bufferSize)
                    throws IOException {
                throw new IOException("not used");
            }

            @Override
            public void abort() {
            }
        }, ReportingSlave.create(), new TransferIndex());
        set(transfer, "_in", new ByteArrayInputStream(new byte[32768]));
        set(transfer, "_out", new OutputStream() {
            private int writes;

            @Override
            public void write(int b) {
            }

            @Override
            public void write(byte[] b, int off, int len) {
                // the client takes the first piece and then nothing
                if (++writes == 2) {
                    try {
                        client.await(20, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        });
        set(transfer, "_direction", Transfer.TRANSFER_SENDING_DOWNLOAD);
        Method loop = Transfer.class.getDeclaredMethod("transfer", Transfer.class);
        loop.setAccessible(true);
        Thread thread = new Thread(() -> {
            try {
                loop.invoke(transfer, new Object[]{null});
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        thread.start();
        Thread.sleep(4500);
        List<TransferStatus> blocked = List.copyOf(REPORTS);
        client.countDown();
        thread.join(10_000);

        assertTrue(blocked.size() >= 2, "reports while blocked: " + blocked.size());
        for (TransferStatus status : blocked) {
            assertEquals(16384, status.getTransfered());
        }
        assertTrue(blocked.get(blocked.size() - 1).getElapsed() > blocked.get(0).getElapsed());
        assertEquals(32768, transfer.getTransferred());
    }
}
