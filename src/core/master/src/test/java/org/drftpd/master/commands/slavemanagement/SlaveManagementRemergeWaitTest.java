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
package org.drftpd.master.commands.slavemanagement;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SlaveManagementRemergeWaitTest {
    private static Queue<String> queueOf(String... items) {
        Queue<String> q = new ConcurrentLinkedQueue<>();
        for (String item : items) {
            q.add(item);
        }
        return q;
    }

    private static void drainLater(Queue<?> q, long delayMillis) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException ignored) {
            }
            q.clear();
        });
        t.setDaemon(true);
        t.start();
    }

    @Test
    @Timeout(10)
    public void testReturnsImmediatelyWhenBothEmpty() {
        assertTrue(SlaveManagement.waitForRemergeQueuesToDrain(queueOf(), queueOf(), () -> true, 5));
    }

    /** Fails with the old && semantics: the CRC queue is empty but the remerge queue is not. */
    @Test
    @Timeout(10)
    public void testKeepsWaitingWhileOnlyRemergeQueueIsFilled() {
        Queue<String> remerge = queueOf("a");
        Queue<String> crc = queueOf();
        drainLater(remerge, 150);
        long start = System.nanoTime();
        assertTrue(SlaveManagement.waitForRemergeQueuesToDrain(remerge, crc, () -> true, 5));
        assertTrue(remerge.isEmpty());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 100);
    }

    @Test
    @Timeout(10)
    public void testKeepsWaitingWhileOnlyCrcQueueIsFilled() {
        Queue<String> remerge = queueOf();
        Queue<String> crc = queueOf("a");
        drainLater(crc, 150);
        assertTrue(SlaveManagement.waitForRemergeQueuesToDrain(remerge, crc, () -> true, 5));
        assertTrue(crc.isEmpty());
    }

    @Test
    @Timeout(10)
    public void testStopsWhenNoLongerCurrent() {
        AtomicBoolean current = new AtomicBoolean(true);
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(100);
            } catch (InterruptedException ignored) {
            }
            current.set(false);
        });
        t.setDaemon(true);
        t.start();
        assertFalse(SlaveManagement.waitForRemergeQueuesToDrain(queueOf("a"), queueOf("b"), current::get, 5));
    }

    @Test
    @Timeout(10)
    public void testStopsOnInterruptAndRestoresFlag() throws Exception {
        CompletableFuture<Boolean[]> result = new CompletableFuture<>();
        Thread waiter = new Thread(() -> {
            boolean drained = SlaveManagement.waitForRemergeQueuesToDrain(queueOf("a"), queueOf("b"), () -> true, 5);
            result.complete(new Boolean[]{drained, Thread.currentThread().isInterrupted()});
        });
        waiter.setDaemon(true);
        waiter.start();
        Thread.sleep(50);
        waiter.interrupt();
        Boolean[] r = result.get(5, TimeUnit.SECONDS);
        assertFalse(r[0]);
        assertTrue(r[1]);
    }

    @Test
    @Timeout(10)
    public void stopsWhenTheQueuesMakeNoProgress() {
        // A dead CRC thread never takes the last entry: the wait must give up instead of hanging forever.
        long start = System.currentTimeMillis();
        assertFalse(SlaveManagement.waitForRemergeQueuesToDrain(queueOf(), queueOf("stuck"), () -> true, 5, 200));
        assertTrue(System.currentTimeMillis() - start < 5000);
    }

    @Test
    @Timeout(10)
    public void progressResetsTheNoProgressLimit() throws Exception {
        Queue<String> crc = queueOf("a", "b", "c");
        Thread drainer = new Thread(() -> {
            try {
                for (int i = 0; i < 3; i++) {
                    Thread.sleep(100);
                    crc.poll();
                }
            } catch (InterruptedException ignored) {
            }
        });
        drainer.setDaemon(true);
        drainer.start();
        // each entry takes 100 ms, the limit is 250 ms without progress: the wait must still succeed
        assertTrue(SlaveManagement.waitForRemergeQueuesToDrain(queueOf(), crc, () -> true, 5, 250));
        drainer.join();
    }

    /** Going offline clears both queues: they are empty, but the remerge did not finish. */
    @Test
    @Timeout(10)
    public void queuesClearedByAnOfflineSlaveAreNotDrained() {
        Queue<String> remerge = queueOf("a");
        AtomicBoolean current = new AtomicBoolean(true);
        assertFalse(SlaveManagement.waitForRemergeQueuesToDrain(remerge, queueOf(), () -> {
            boolean before = current.getAndSet(false);
            remerge.clear();
            return before;
        }, 5));
    }

    @Test
    @Timeout(10)
    public void aGrowingQueueIsProgress() throws Exception {
        Queue<String> crc = queueOf("a");
        Thread filler = new Thread(() -> {
            try {
                for (int i = 0; i < 12; i++) {
                    Thread.sleep(100);
                    crc.add("more");
                }
            } catch (InterruptedException ignored) {
            }
            crc.clear();
        });
        filler.setDaemon(true);
        filler.start();
        // 1.2 s of growing with a limit of 800 ms: gives up when only a smaller total counts
        assertTrue(SlaveManagement.waitForRemergeQueuesToDrain(queueOf(), crc, () -> true, 5, 800));
        filler.join();
    }
}
