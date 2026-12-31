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

import org.drftpd.common.exceptions.TransferSlowException;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.common.slave.Connection;
import org.drftpd.common.slave.TransferIndex;
import org.drftpd.slave.Slave;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The minimum speed check of the transfer loop, against a client which sends nothing. */
class TransferMinSpeedGraceTest {

    static class SilentSlave extends Slave {
        SilentSlave() throws Exception {
            super(null);
        }

        static SilentSlave create() throws Exception {
            Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (SilentSlave) ((sun.misc.Unsafe) f.get(null)).allocateInstance(SilentSlave.class);
        }

        @Override
        public synchronized void sendResponse(AsyncResponse response) {
        }

        @Override
        public boolean getDownloadProgress() {
            return true; // the default, the constructor does not run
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

    /** @return how long the transfer ran before it was found too slow */
    private static long millisUntilSlow(long graceMillis) throws Exception {
        Transfer transfer = new Transfer(new Connection() {
            @Override
            public java.net.Socket connect(String[] cipherSuites, String[] sslProtocols, int bufferSize)
                    throws IOException {
                throw new IOException("not used");
            }

            @Override
            public void abort() {
            }
        }, SilentSlave.create(), new TransferIndex());
        set(transfer, "_in", new InputStream() {
            @Override
            public int read() {
                return -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return 0;
            }
        });
        set(transfer, "_out", new ByteArrayOutputStream());
        transfer.setMinSpeed(1000);
        transfer.setMinSpeedGrace(graceMillis);

        Method loop = Transfer.class.getDeclaredMethod("transfer", Transfer.class);
        loop.setAccessible(true);
        long start = System.currentTimeMillis();
        InvocationTargetException e = assertThrows(InvocationTargetException.class,
                () -> loop.invoke(transfer, new Object[]{null}));
        assertInstanceOf(TransferSlowException.class, e.getCause());
        return System.currentTimeMillis() - start;
    }

    @Test
    void withoutGraceTheFirstCheckIsAfterHalfASecond() throws Exception {
        long millis = millisUntilSlow(0);
        assertTrue(millis >= 450 && millis < 1500, "took " + millis);
    }

    @Test
    void duringTheGraceTimeNothingIsChecked() throws Exception {
        long millis = millisUntilSlow(1500);
        assertTrue(millis >= 1950, "took " + millis);
    }
}
