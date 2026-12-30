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

import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.RemergeWindows;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The remerge window of a slave is closed by the RemergeThread when the remerge queue is drained. The thread is a
 * Thread subclass, so a bare getName() there names the thread, not the slave.
 */
public class RemoteSlaveRemergeThreadTest {

    /** Does not write the slave to disk nor touch the global context when the remerge ends. */
    private static class QuietSlave extends RemoteSlave {
        QuietSlave() {
            super("remergeslave");
        }

        @Override
        public void setProperty(String name, String value) {
        }

        @Override
        protected void makeAvailableAfterRemerge() {
        }
    }

    @AfterEach
    void cleanUp() {
        RemergeWindows.close("remergeslave");
    }

    @Test
    public void remergeThreadClosesTheWindowOfItsSlave() throws Exception {
        QuietSlave slave = new QuietSlave();
        slave.setRemerging(true);
        assertTrue(RemergeWindows.isOpen("remergeslave"));

        // an empty "queue finished" message: the thread closes the window and ends
        slave.putRemergeQueue(new RemergeMessage(slave));
        Field f = RemoteSlave.class.getDeclaredField("_remergeThread");
        f.setAccessible(true);
        Thread thread = (Thread) f.get(slave);
        thread.join(10_000);

        assertFalse(thread.isAlive());
        assertFalse(RemergeWindows.isOpen("remergeslave"));
    }

    /** The thread waits for the crc queue before it ends: a remerge queued meanwhile must not be left behind. */
    @Test
    public void remergeQueuedWhileTheThreadEndsIsProcessed() throws Exception {
        QuietSlave slave = new QuietSlave();
        // put there directly, so that no crc thread takes it
        slave.getCRCQueue().add(new FileHandle("/file"));
        slave.putRemergeQueue(new RemergeMessage(slave));
        waitUntilEmpty(slave);
        slave.putRemergeQueue(new RemergeMessage(slave));
        assertFalse(slave.getRemergeQueue().isEmpty());

        slave.getCRCQueue().clear();
        waitUntilEmpty(slave);
    }

    private static void waitUntilEmpty(RemoteSlave slave) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!slave.getRemergeQueue().isEmpty() && System.nanoTime() < end) {
            Thread.sleep(5);
        }
        assertTrue(slave.getRemergeQueue().isEmpty(), "entries left in the remerge queue");
    }
}
