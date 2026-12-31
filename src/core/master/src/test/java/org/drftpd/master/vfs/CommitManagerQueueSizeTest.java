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

public class CommitManagerQueueSizeTest {

    private static class Item implements Commitable {
        private final String _name;
        private int _writes;
        private Runnable _onWrite = () -> {
        };

        Item(String name) {
            _name = name;
        }

        @Override
        public void commit() {
        }

        @Override
        public void writeToDisk() {
            _writes++;
            _onWrite.run();
        }

        @Override
        public String descriptiveName() {
            return _name;
        }
    }

    @Test
    public void queueSizeFollowsAddAndRemove() {
        CommitManager cm = CommitManager.getCommitManager();
        int before = cm.getQueueSize();
        Item a = new Item("a");
        Item b = new Item("b");

        cm.add(a);
        cm.add(a); // already queued, ignored
        cm.add(b);
        assertEquals(before + 2, cm.getQueueSize());

        assertTrue(cm.remove(a));
        assertFalse(cm.remove(a), "a second remove must report that nothing was removed");
        assertEquals(before + 1, cm.getQueueSize());

        assertTrue(cm.remove(b));
        assertEquals(before, cm.getQueueSize());
    }

    @Test
    public void concurrentRemovesAreCountedExactlyOnce() throws Exception {
        CommitManager cm = CommitManager.getCommitManager();
        int before = cm.getQueueSize();
        List<Item> items = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            Item item = new Item("item" + i);
            items.add(item);
            cm.add(item);
        }

        // Several threads race to remove the same items, like the commit thread and remove() can
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger removed = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            futures.add(pool.submit(() -> {
                start.await();
                for (Item item : items) {
                    if (cm.remove(item)) {
                        removed.incrementAndGet();
                    }
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> future : futures) {
            future.get(30, TimeUnit.SECONDS); // rethrows anything a worker thread threw
        }
        pool.shutdown();

        // Every item is reported removed by exactly one thread, and the size ends where it began
        assertEquals(items.size(), removed.get());
        assertEquals(before, cm.getQueueSize());
    }

    @Test
    public void onlyWhatIsOldEnoughIsWrittenAndLeavesTheQueue() {
        CommitManager cm = new CommitManager();
        Item item = new Item("item");
        cm.add(item);

        cm.writeQueued(Long.MIN_VALUE);
        assertEquals(0, item._writes);
        assertTrue(cm.contains(item));

        cm.writeQueued(Long.MAX_VALUE);
        assertEquals(1, item._writes);
        assertFalse(cm.contains(item));
        assertEquals(0, cm.getQueueSize());
    }

    @Test
    public void anItemRemovedDuringThePassIsNotWritten() {
        CommitManager cm = new CommitManager();
        Item first = new Item("first");
        Item deleted = new Item("deleted");
        first._onWrite = () -> cm.remove(deleted);
        cm.add(first);
        cm.add(deleted);

        cm.writeQueued(Long.MAX_VALUE);
        assertEquals(1, first._writes);
        assertEquals(0, deleted._writes);
    }

    @Test
    public void anItemRemovedAndQueuedAgainDuringItsWriteStaysQueued() {
        CommitManager cm = new CommitManager();
        Item item = new Item("item");
        item._onWrite = () -> {
            if (item._writes == 1) {
                cm.remove(item);
                cm.add(item);
            }
        };
        cm.add(item);

        cm.writeQueued(Long.MAX_VALUE);
        assertTrue(cm.contains(item), "the second change would never be written");
        cm.writeQueued(Long.MAX_VALUE);
        assertEquals(2, item._writes);
        assertFalse(cm.contains(item));
    }
}
