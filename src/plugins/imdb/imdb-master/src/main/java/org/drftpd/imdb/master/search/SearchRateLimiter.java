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
package org.drftpd.imdb.master.search;

import java.util.ArrayDeque;
import java.util.function.LongSupplier;

/**
 * At most {@code maxPerMinute} searches in any sliding minute. A refused search is not dropped:
 * the caller keeps it in the IMDB queue and tries again later.
 */
public final class SearchRateLimiter {
    static final long WINDOW_MILLIS = 60_000L;

    private final int _maxPerMinute;
    private final LongSupplier _clock;
    private final ArrayDeque<Long> _recent = new ArrayDeque<>();

    public SearchRateLimiter(int maxPerMinute, LongSupplier clock) {
        _maxPerMinute = maxPerMinute;
        _clock = clock;
    }

    public synchronized boolean tryAcquire() {
        long now = _clock.getAsLong();
        while (!_recent.isEmpty() && _recent.peekFirst() <= now - WINDOW_MILLIS) {
            _recent.pollFirst();
        }
        if (_recent.size() >= _maxPerMinute) {
            return false;
        }
        _recent.addLast(now);
        return true;
    }
}
