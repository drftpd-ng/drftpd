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
 * Remembers when each running transfer last moved a byte. No dependency on the master, so it can be unit
 * tested. Not thread safe, the stall scanner is the only user.
 */
final class StallTracker {

    private static final class State {
        private final long firstSeen;
        private long lastMoved;
        private long bytes;
        private boolean fired;

        private State(long now, long bytes) {
            this.firstSeen = now;
            this.lastMoved = now;
            this.bytes = bytes;
        }
    }

    private final Map<String, State> _states = new HashMap<>();

    /**
     * @param key         identifies one transfer
     * @param bytes       transferred so far
     * @param stallMillis time without a byte that makes a stall
     * @param graceMillis time at the start of the transfer that does not count
     * @return true once per transfer, when no byte has moved for stallMillis after the grace time
     */
    boolean stalled(String key, long bytes, long now, long stallMillis, long graceMillis) {
        State state = _states.computeIfAbsent(key, k -> new State(now, bytes));
        if (bytes != state.bytes) {
            state.bytes = bytes;
            state.lastMoved = now;
        }
        long idleSince = Math.max(state.lastMoved, state.firstSeen + graceMillis);
        if (state.fired || now - idleSince < stallMillis) {
            return false;
        }
        state.fired = true;
        return true;
    }

    /** Forgets every transfer that is not in {@code running}. */
    void retain(Set<String> running) {
        _states.keySet().retainAll(running);
    }

    void clear() {
        _states.clear();
    }

    int size() {
        return _states.size();
    }
}
