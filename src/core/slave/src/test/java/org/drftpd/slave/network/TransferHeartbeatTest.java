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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A client which stops taking a download: the slave keeps telling the master how far it got. */
class TransferHeartbeatTest {

    private static final List<TransferStatus> REPORTS = new CopyOnWriteArrayList<>();

    static class ReportingSlave extends Slave {
        private boolean _progress;

        ReportingSlave() throws Exception {
            super(null);
        }

        static ReportingSlave create(boolean progress) throws Exception {
            Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            ReportingSlave slave =
                    (ReportingSlave) ((sun.misc.Unsafe) f.get(null)).allocateInstance(ReportingSlave.class);
            slave._progress = progress;
            return slave;
        }

        @Override
        public boolean getDownloadProgress() {
            return _progress;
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

    private static class NoConnection extends Connection {
        @Override
        public java.net.Socket connect(String[] cipherSuites, String[] sslProtocols, int bufferSize)
                throws IOException {
            throw new IOException("not used");
        }

        @Override
        public void abort() {
        }
    }

    /**
     * Sends 32 KB to a client which blocks the given write.
     *
     * @return what was reported while it blocked
     */
    private static List<TransferStatus> download(boolean progress, int blockedWrite, List<Integer> sizes)
            throws Exception {
        REPORTS.clear();
        CountDownLatch client = new CountDownLatch(1);
        Transfer transfer = new Transfer(new NoConnection(), ReportingSlave.create(progress), new TransferIndex());
        set(transfer, "_in", new ByteArrayInputStream(new byte[32768]));
        set(transfer, "_out", new OutputStream() {
            private int writes;

            @Override
            public void write(int b) {
            }

            @Override
            public void write(byte[] b, int off, int len) {
                sizes.add(len);
                if (++writes == blockedWrite) {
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
        assertEquals(32768, transfer.getTransferred());
        return blocked;
    }

    @Test
    void aBlockedWriteIsReportedWithTheBytesWhichWentOut() throws Exception {
        List<Integer> sizes = new CopyOnWriteArrayList<>();
        // the client takes the first piece and then nothing
        List<TransferStatus> blocked = download(true, 2, sizes);

        assertEquals(List.of(16384, 16384), sizes);
        assertTrue(blocked.size() >= 2, "reports while blocked: " + blocked.size());
        for (TransferStatus status : blocked) {
            assertEquals(16384, status.getTransfered());
        }
        assertTrue(blocked.get(blocked.size() - 1).getElapsed() > blocked.get(0).getElapsed());
    }

    @Test
    void withoutProgressTheBufferIsWrittenAtOnceAndNothingIsReported() throws Exception {
        List<Integer> sizes = new CopyOnWriteArrayList<>();
        List<TransferStatus> blocked = download(false, 1, sizes);

        assertEquals(List.of(32768), sizes);
        assertEquals(List.of(), blocked);
    }

    @Test
    void anAbortDuringTheReportIsNotSentAsAGoodEnd() throws Exception {
        REPORTS.clear();
        boolean[] abort = {false};
        Transfer transfer = new Transfer(new NoConnection(), ReportingSlave.create(true), new TransferIndex()) {
            @Override
            public TransferStatus getTransferStatus() {
                if (abort[0]) {
                    // the abort comes after the report was decided on, before its status is made
                    abort("test");
                }
                return super.getTransferStatus();
            }
        };
        set(transfer, "_writing", true);
        set(transfer, "_lastReport", System.nanoTime() - TimeUnit.SECONDS.toNanos(5));
        Method report = Transfer.class.getDeclaredMethod("reportWhileWriting");
        report.setAccessible(true);

        abort[0] = true;
        report.invoke(transfer);
        assertEquals(List.of(), REPORTS);

        // the same without an abort is reported
        Transfer running = new Transfer(new NoConnection(), ReportingSlave.create(true), new TransferIndex());
        set(running, "_writing", true);
        set(running, "_lastReport", System.nanoTime() - TimeUnit.SECONDS.toNanos(5));
        report.invoke(running);
        assertEquals(1, REPORTS.size());
        assertFalse(REPORTS.getFirst().isFinished());
    }
}
