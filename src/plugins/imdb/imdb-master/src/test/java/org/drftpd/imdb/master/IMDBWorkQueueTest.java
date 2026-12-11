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
package org.drftpd.imdb.master;

import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IMDBWorkQueueTest {

    private static IMDBQueueItem nfo(String path) {
        return new IMDBQueueItem(new DirectoryHandle(path), IMDBQueueItem.Kind.NFO, false);
    }

    private static IMDBQueueItem search(String path) {
        return new IMDBQueueItem(new DirectoryHandle(path), IMDBQueueItem.Kind.SEARCH, true);
    }

    @Test
    void nfoItemsGoBeforeSearches() {
        IMDBWorkQueue q = new IMDBWorkQueue();
        IMDBQueueItem s1 = search("/MOVIES/a");
        IMDBQueueItem s2 = search("/MOVIES/b");
        IMDBQueueItem n1 = nfo("/MOVIES/c");
        q.add(s1);
        q.add(s2);
        q.add(n1);
        assertSame(n1, q.poll());
        assertSame(s1, q.poll());
        IMDBQueueItem n2 = nfo("/MOVIES/d");
        q.add(n2);
        assertSame(n2, q.poll());
        assertSame(s2, q.poll());
        assertNull(q.poll());
        assertEquals(0, q.size());
    }

    @Test
    void queuedDuplicatesAreMerged() {
        IMDBWorkQueue q = new IMDBWorkQueue();
        assertTrue(q.add(nfo("/MOVIES/a")));
        assertFalse(q.add(nfo("/MOVIES/a")));
        // Other kind or other directory is other work
        assertTrue(q.add(search("/MOVIES/a")));
        assertTrue(q.add(nfo("/MOVIES/b")));
        assertEquals(3, q.size());
        // Once taken, the same work can be queued again (an NFO uploaded while the first is read)
        IMDBQueueItem taken = q.poll();
        assertTrue(q.add(nfo(taken.dir().getPath())));
    }

    @Test
    void searchQueueIsCapped() {
        IMDBWorkQueue q = new IMDBWorkQueue(2);
        assertTrue(q.add(search("/MOVIES/a")));
        assertTrue(q.add(search("/MOVIES/b")));
        assertFalse(q.add(search("/MOVIES/c")));
        // NFO items are never dropped
        assertTrue(q.add(nfo("/MOVIES/c")));
        assertEquals(3, q.size());
        q.poll();
        q.poll();
        assertTrue(q.add(search("/MOVIES/c")));
    }

    @Test
    void nfoIsPendingWhileQueuedOrBeingRead() {
        IMDBWorkQueue q = new IMDBWorkQueue();
        assertFalse(q.isNfoPending("/MOVIES/a"));
        q.add(search("/MOVIES/a"));
        assertFalse(q.isNfoPending("/MOVIES/a"));
        q.add(nfo("/MOVIES/a"));
        assertTrue(q.isNfoPending("/MOVIES/a"));
        IMDBQueueItem item = q.poll();
        assertTrue(q.isNfoPending("/MOVIES/a"));
        q.done(item);
        assertFalse(q.isNfoPending("/MOVIES/a"));
    }
}
