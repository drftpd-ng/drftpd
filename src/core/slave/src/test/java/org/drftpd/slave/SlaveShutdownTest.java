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
package org.drftpd.slave;

import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Slave.shutdown() is called at the same time by the master's SHUTDOWN command and by the main thread
 * whose read fails once the connection closes. Both used to check and null the same fields, and the
 * second one hit a NullPointerException on _socket.close().
 */
public class SlaveShutdownTest {

    /** An output stream whose flush() takes a while and counts how many threads are inside at once. */
    static class SlowOut extends ObjectOutputStream {
        final AtomicInteger inside = new AtomicInteger();
        final AtomicInteger most = new AtomicInteger();

        SlowOut() throws IOException {
            super();
        }

        @Override
        public void flush() {
            most.accumulateAndGet(inside.incrementAndGet(), Math::max);
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                inside.decrementAndGet();
            }
        }

        @Override
        public void close() {
        }
    }

    private static Slave newSlave() throws Exception {
        // the constructor connects to the master, so build the object without it
        Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object unsafe = f.get(null);
        return (Slave) unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, Slave.class);
    }

    private static void set(Slave slave, String name, Object value) throws Exception {
        Field f = Slave.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(slave, value);
    }

    private static Object get(Slave slave, String name) throws Exception {
        Field f = Slave.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(slave);
    }

    @Test
    public void twoShutdownsAtOnceDoNotOverlap() throws Exception {
        Slave slave = newSlave();
        SlowOut out = new SlowOut();
        set(slave, "_sout", out);
        set(slave, "_socket", (SSLSocket) SSLSocketFactory.getDefault().createSocket());
        slave.setOnline(true);

        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        Thread[] threads = new Thread[2];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> {
                try {
                    start.await();
                    slave.shutdown();
                } catch (Throwable t) {
                    errors.add(t);
                }
            }, "shutdown-" + i);
            threads[i].start();
        }
        start.countDown();
        for (Thread t : threads) {
            t.join(10_000);
            assertFalse(t.isAlive(), t.getName() + " still running");
        }

        assertEquals(List.of(), errors);
        assertEquals(1, out.most.get(), "both shutdowns were closing the connection at the same time");
        assertNull(get(slave, "_sout"));
        assertNull(get(slave, "_socket"));
        assertFalse(slave.isOnline());
    }

    @Test
    public void secondShutdownIsHarmless() throws Exception {
        Slave slave = newSlave();
        set(slave, "_sout", new SlowOut());
        set(slave, "_socket", (SSLSocket) SSLSocketFactory.getDefault().createSocket());
        slave.setOnline(true);

        slave.shutdown();
        assertDoesNotThrow(slave::shutdown);
        assertNull(get(slave, "_sout"));
        assertNull(get(slave, "_socket"));
        assertFalse(slave.isOnline());
    }
}
