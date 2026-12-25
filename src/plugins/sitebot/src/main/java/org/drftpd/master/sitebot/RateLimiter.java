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
package org.drftpd.master.sitebot;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Limits how often the bot reacts to requests of other IRC users. There are two limits, each a
 * number of requests accepted at once (burst) and the time after which one more is accepted: one
 * for all senders together, which always holds, and a lower one per sender, so that a single
 * sender does not use up what is left for the others.
 * <p>
 * Refused requests are not queued and change neither limit. Memory is bounded: a sender is only
 * remembered after an accepted request and until its own limit is unused again, so there are
 * never more than about burst + senderBurst * senderInterval / interval of them.
 */
final class RateLimiter {

    /** At most one refusal is reported for the log in this time */
    static final long LOG_INTERVAL_MILLIS = 60_000L;

    private final int _burst;
    private final long _interval;
    private final int _senderBurst;
    private final long _senderInterval;
    private final LongSupplier _clock;

    // A limit is kept as the time when it is unused again: every accepted request moves it one
    // interval further, and it may be at most (burst - 1) intervals ahead to accept another one
    private long _unusedAt;
    private final Map<String, Long> _senderUnusedAt = new HashMap<>();

    private long _refused = 0;
    private boolean _hasReported = false;
    private long _reportedAt;

    /**
     * @param burst                requests accepted at once from all senders together
     * @param intervalMillis       time after which one more is accepted
     * @param senderBurst          requests accepted at once from one sender
     * @param senderIntervalMillis time after which one more is accepted from that sender
     * @param clock                time in milliseconds
     */
    RateLimiter(int burst, long intervalMillis, int senderBurst, long senderIntervalMillis, LongSupplier clock) {
        _burst = burst;
        _interval = intervalMillis;
        _senderBurst = senderBurst;
        _senderInterval = senderIntervalMillis;
        _clock = clock;
        _unusedAt = clock.getAsLong();
    }

    /** A clock that does not jump when the system time is changed */
    static long monotonicMillis() {
        return System.nanoTime() / 1_000_000L;
    }

    /**
     * @return true if a request of sender is accepted now, false if it has to be dropped
     */
    synchronized boolean accept(String sender) {
        long now = _clock.getAsLong();
        _senderUnusedAt.values().removeIf(unusedAt -> unusedAt <= now);
        long unusedAt = Math.max(_unusedAt, now);
        long senderUnusedAt = _senderUnusedAt.getOrDefault(sender, now);
        if (unusedAt - now > (_burst - 1) * _interval
                || senderUnusedAt - now > (_senderBurst - 1) * _senderInterval) {
            _refused++;
            return false;
        }
        _unusedAt = unusedAt + _interval;
        _senderUnusedAt.put(sender, senderUnusedAt + _senderInterval);
        return true;
    }

    /**
     * Tells whether a request of sender is refused because of the sender's own limit, without
     * accepting it otherwise. To refuse such a request before doing any work for it.
     *
     * @return true if the request has to be dropped, false if {@link #accept} has to decide
     */
    synchronized boolean refusesSender(String sender) {
        long now = _clock.getAsLong();
        if (_senderUnusedAt.getOrDefault(sender, now) - now <= (_senderBurst - 1) * _senderInterval) {
            return false;
        }
        _refused++;
        return true;
    }

    /**
     * To be called after a refusal, for the log.
     *
     * @return the number of requests refused since the last report, or 0 if the last report is
     * less than {@link #LOG_INTERVAL_MILLIS} ago and nothing should be logged
     */
    synchronized long takeRefusedReport() {
        long now = _clock.getAsLong();
        if (_hasReported && now - _reportedAt < LOG_INTERVAL_MILLIS) {
            return 0;
        }
        _hasReported = true;
        _reportedAt = now;
        long refused = _refused;
        _refused = 0;
        return refused;
    }

    /** @return the number of senders remembered */
    synchronized int size() {
        return _senderUnusedAt.size();
    }
}
