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
import org.drftpd.common.slave.TransferIndex;
import org.drftpd.common.util.PortRange;
import org.drftpd.slave.Slave;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.SocketException;

import static org.junit.jupiter.api.Assertions.*;

/** A file that is downloaded while it is still being uploaded: the download ends the way the upload does. */
class TransferOfRunningUploadTest {
    private static final byte[] FIRST = {1, 2, 3};
    private static final byte[] LAST = {4, 5};

    private interface Step {
        void run() throws Exception;
    }

    /** What has been written to the file so far. The step runs once, when the reader first gets to the end. */
    private static class GrowingFile extends InputStream {
        private final ByteArrayOutputStream _data = new ByteArrayOutputStream();
        private final Step _atEnd;
        private int _pos = 0;
        private boolean _stepDone = false;

        GrowingFile(Step atEnd) {
            _atEnd = atEnd;
            _data.write(FIRST, 0, FIRST.length);
        }

        @Override
        public int read() {
            throw new UnsupportedOperationException();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            byte[] data = _data.toByteArray();
            if (_pos < data.length) {
                int count = Math.min(len, data.length - _pos);
                System.arraycopy(data, _pos, b, off, count);
                _pos += count;
                return count;
            }
            if (!_stepDone) {
                _stepDone = true;
                try {
                    _atEnd.run();
                } catch (Exception e) {
                    throw new IOException("test step failed", e);
                }
            }
            return -1;
        }
    }

    private static Transfer newTransfer(InputStream in, OutputStream out) throws Exception {
        Slave slave = TransferListenerExpiryTest.RecordingSlave.create();
        PassiveConnection listener = new PassiveConnection(null, new PortRange(0), false,
                InetAddress.getLoopbackAddress());
        Transfer transfer = new Transfer(listener, slave, new TransferIndex());
        listener.abort();
        set(transfer, "_in", in);
        set(transfer, "_out", out);
        return transfer;
    }

    private static void set(Transfer transfer, String field, Object value) throws Exception {
        Field f = Transfer.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(transfer, value);
    }

    private static void run(Transfer transfer, Transfer associatedUpload) throws Exception {
        Method m = Transfer.class.getDeclaredMethod("transfer", Transfer.class);
        m.setAccessible(true);
        try {
            m.invoke(transfer, associatedUpload);
        } catch (InvocationTargetException e) {
            throw (Exception) e.getCause();
        }
    }

    private static InputStream brokenConnection() {
        return new InputStream() {
            @Override
            public int read() throws IOException {
                throw new SocketException("Connection reset");
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                throw new SocketException("Connection reset");
            }
        };
    }

    @Test
    void downloadGetsTheLastBytesOfAnUploadThatCompletes() throws Exception {
        Transfer[] upload = new Transfer[1];
        GrowingFile[] file = new GrowingFile[1];
        // the upload writes its last bytes and ends right after the download saw the end of the file
        file[0] = new GrowingFile(() -> run(upload[0], null));
        upload[0] = newTransfer(new ByteArrayInputStream(LAST), file[0]._data);
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        Transfer download = newTransfer(file[0], received);

        run(download, upload[0]);

        assertArrayEquals(new byte[]{1, 2, 3, 4, 5}, received.toByteArray());
        assertEquals(5, download.getTransferStatus().getTransfered());
        assertTrue(download.getTransferStatus().isFinished());
    }

    @Test
    void downloadFailsWhenTheUploadLosesItsConnection() throws Exception {
        Transfer upload = newTransfer(brokenConnection(), new ByteArrayOutputStream());
        Transfer download = newTransfer(new GrowingFile(
                () -> assertThrows(IOException.class, () -> run(upload, null))), new ByteArrayOutputStream());

        IOException e = assertThrows(IOException.class, () -> run(download, upload));
        assertTrue(e.getMessage().contains("the file is incomplete"), e.getMessage());
    }

    @Test
    void downloadFailsWhenTheUploadIsAborted() throws Exception {
        // aborted by the master, the thread of the upload has not ended yet
        Transfer upload = newTransfer(brokenConnection(), new ByteArrayOutputStream());
        Transfer download = newTransfer(new GrowingFile(() -> upload.abort("File is being deleted")),
                new ByteArrayOutputStream());

        IOException e = assertThrows(IOException.class, () -> run(download, upload));
        assertTrue(e.getMessage().contains("the file is incomplete"), e.getMessage());
    }

    @Test
    void anAbortAfterTheUploadCompletedDoesNotFailTheDownload() throws Exception {
        Transfer upload = newTransfer(new ByteArrayInputStream(LAST), new ByteArrayOutputStream());
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        Transfer download = newTransfer(new GrowingFile(() -> {
            run(upload, null);
            upload.abort("connection closed");
        }), received);

        run(download, upload);

        assertArrayEquals(FIRST, received.toByteArray());
    }
}
