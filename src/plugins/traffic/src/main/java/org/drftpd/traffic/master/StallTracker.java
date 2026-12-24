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
package org.drftpd.traffic.master;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * How long each running transfer has moved no byte, as far as its slave has said so. Only the time between two
 * reports of the slave counts: without a report nothing is known, whether the link to the slave hangs, the
 * slave is busy with a buffer or throttling, or the data connection is not up yet. Used by one thread.
 */
final class StallTracker {

    /* slaves report once a second: a longer gap between two reports says nothing about the time in between */
    static final long MAX_STEP_MILLIS = 3000;

    private static final class State {
        private long bytes;
        private long elapsed;
        private long seenNanos;
        private long idle;
        private boolean acted;
    }

    private final Map<String, State> _states = new HashMap<>();

    /**
     * @param key         identifies one transfer
     * @param bytes       transferred so far, as last reported
     * @param elapsed     the time of that report on the clock of the slave, from the start of the transfer
     * @param nowNanos    System.nanoTime() of the master
     * @param stallMillis time without a byte that makes a stall
     * @param graceMillis time at the start of the transfer that does not count
     * @return true when no byte has moved for stallMillis, until {@link #acted(String)} is called
     */
    boolean stalled(String key, long bytes, long elapsed, long nowNanos, long stallMillis, long graceMillis) {
        State state = _states.get(key);
        if (state == null) {
            state = new State();
            state.bytes = bytes;
            state.elapsed = elapsed;
            state.seenNanos = nowNanos;
            _states.put(key, state);
            return false;
        }
        if (bytes != state.bytes) {
            state.bytes = bytes;
            state.idle = 0;
            state.acted = false;
        } else if (elapsed > state.elapsed) {
            long step = Math.min(elapsed - state.elapsed, (nowNanos - state.seenNanos) / 1_000_000);
            step = Math.min(Math.min(step, MAX_STEP_MILLIS), elapsed - graceMillis);
            state.idle += Math.max(0, step);
        }
        if (elapsed != state.elapsed) {
            state.elapsed = elapsed;
            state.seenNanos = nowNanos;
        }
        return !state.acted && state.idle >= stallMillis;
    }

    void acted(String key) {
        State state = _states.get(key);
        if (state != null) {
            state.acted = true;
        }
    }

    /** Forgets every transfer that is not in {@code running}. */
    void retain(Set<String> running) {
        _states.keySet().retainAll(running);
    }

    int size() {
        return _states.size();
    }
}
