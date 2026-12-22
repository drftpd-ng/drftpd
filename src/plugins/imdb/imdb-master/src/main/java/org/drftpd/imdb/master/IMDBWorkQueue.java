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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The work of the {@link IMDBThread}: NFO items always go before name searches, so a search
 * backlog never delays the announce of an uploaded NFO. An item that is already queued (same kind,
 * same directory) is not queued twice; once taken it can be queued again. The search queue holds at
 * most {@link #MAX_SEARCHES} items, more are dropped.
 */
public final class IMDBWorkQueue {
    private static final Logger logger = LogManager.getLogger(IMDBWorkQueue.class);

    static final int MAX_SEARCHES = 1000;

    private final ConcurrentLinkedQueue<IMDBQueueItem> _nfo = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<IMDBQueueItem> _search = new ConcurrentLinkedQueue<>();
    private final Set<String> _queued = ConcurrentHashMap.newKeySet();
    private final AtomicInteger _searchCount = new AtomicInteger();
    private final int _maxSearches;
    private volatile IMDBQueueItem _current;

    public IMDBWorkQueue() {
        this(MAX_SEARCHES);
    }

    IMDBWorkQueue(int maxSearches) {
        _maxSearches = maxSearches;
    }

    private static String key(IMDBQueueItem.Kind kind, String path) {
        return kind + ":" + path;
    }

    private static String key(IMDBQueueItem item) {
        return key(item.kind(), item.dir().getPath());
    }

    /**
     * @return true if queued, false if the same work was already queued or the search queue is full
     */
    public boolean add(IMDBQueueItem item) {
        String key = key(item);
        if (!_queued.add(key)) {
            return false;
        }
        if (item.kind() == IMDBQueueItem.Kind.NFO) {
            _nfo.add(item);
            return true;
        }
        if (_searchCount.incrementAndGet() > _maxSearches) {
            _searchCount.decrementAndGet();
            _queued.remove(key);
            logger.debug("IMDB search queue full ({} items), dropping {}", _maxSearches, item.dir().getPath());
            return false;
        }
        _search.add(item);
        return true;
    }

    /**
     * @return the next item, NFO items first, or null. Call {@link #done(IMDBQueueItem)} when finished.
     */
    public IMDBQueueItem poll() {
        IMDBQueueItem item = _nfo.poll();
        if (item == null) {
            item = _search.poll();
            if (item != null) {
                _searchCount.decrementAndGet();
            }
        }
        if (item != null) {
            _queued.remove(key(item));
            _current = item;
        }
        return item;
    }

    public void done(IMDBQueueItem item) {
        if (_current == item) {
            _current = null;
        }
    }

    /**
     * @return true while the NFO of this directory is queued or being read
     */
    public boolean isNfoPending(String path) {
        IMDBQueueItem current = _current;
        return _queued.contains(key(IMDBQueueItem.Kind.NFO, path))
                || (current != null && current.kind() == IMDBQueueItem.Kind.NFO && current.dir().getPath().equals(path));
    }

    public int size() {
        return _nfo.size() + _searchCount.get();
    }
}
