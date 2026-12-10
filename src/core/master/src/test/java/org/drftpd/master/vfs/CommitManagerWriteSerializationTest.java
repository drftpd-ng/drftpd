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
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307, USA.
 */
package org.drftpd.master.vfs;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Two threads writing the same object (the commit thread and an FTP connection calling writeImmediately())
 * must not write its file at the same time.
 */
public class CommitManagerWriteSerializationTest {

    private static class SlowItem implements Commitable {
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();
        final AtomicInteger writes = new AtomicInteger();

        @Override
        public void commit() {
        }

        @Override
        public void writeToDisk() {
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                inFlight.decrementAndGet();
                writes.incrementAndGet();
            }
        }

        @Override
        public String descriptiveName() {
            return "slow";
        }
    }

    @Test
    public void writesOfOneObjectNeverOverlap() throws Exception {
        CommitManager cm = CommitManager.getCommitManager();
        SlowItem item = new SlowItem();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < 10; i++) {
                    cm.writeImmediately(item);
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get(60, TimeUnit.SECONDS);
        }
        pool.shutdown();
        assertEquals(80, item.writes.get());
        assertEquals(1, item.maxInFlight.get(), "two writes of the same object ran at the same time");
    }

    @Test
    public void writeLocksAreReleasedAfterEachWrite() throws Exception {
        CommitManager cm = CommitManager.getCommitManager();
        SlowItem a = new SlowItem();
        SlowItem b = new SlowItem();
        // a lock left held by a failed write would block every later write of objects on the same stripe
        cm.writeImmediately(a);
        cm.writeImmediately(b);
        assertFalse(CommitManager.writeLockFor(a).isLocked());
        assertFalse(CommitManager.writeLockFor(b).isLocked());
        assertEquals(1, a.writes.get());
        assertEquals(1, b.writes.get());
    }
}
