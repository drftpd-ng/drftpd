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
package org.drftpd.master.sitebot.commands;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Counts failed password checks per key (an IRC nick!user@host, an ftp user name) and refuses
 * further checks for a while once a key has failed too often. The delay doubles with every
 * further failure. Memory is bounded: keys without a failure for FORGET_AFTER_MILLIS are dropped
 * when seen again, and past MAX_KEYS the least recently used keys are forgotten first.
 */
final class PasswordFailureThrottle {

    // Failures allowed before checks are refused
    static final int FREE_FAILURES = 3;
    static final long FIRST_DELAY_MILLIS = 60L * 1000L;
    static final long MAX_DELAY_MILLIS = 30L * 60L * 1000L;
    // Failures are forgotten when there was none for this long
    static final long FORGET_AFTER_MILLIS = 60L * 60L * 1000L;
    static final int MAX_KEYS = 4096;

    private static final class Failures {
        private int _count;
        private long _last;
        private long _refusedUntil;
    }

    private final LinkedHashMap<String, Failures> _failures = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Failures> eldest) {
            return size() > MAX_KEYS;
        }
    };

    /**
     * @return true if password checks for key are refused at time now
     */
    synchronized boolean isRefused(String key, long now) {
        if (key == null) {
            return false;
        }
        Failures f = _failures.get(key);
        if (f != null && now - f._last > FORGET_AFTER_MILLIS) {
            _failures.remove(key);
            return false;
        }
        return f != null && now < f._refusedUntil;
    }

    synchronized void failure(String key, long now) {
        if (key == null) {
            return;
        }
        Failures f = _failures.get(key);
        if (f == null || now - f._last > FORGET_AFTER_MILLIS) {
            f = new Failures();
            _failures.put(key, f);
        }
        f._count++;
        f._last = now;
        if (f._count >= FREE_FAILURES) {
            int doublings = Math.min(f._count - FREE_FAILURES, 10);
            f._refusedUntil = now + Math.min(FIRST_DELAY_MILLIS << doublings, MAX_DELAY_MILLIS);
        }
    }

    synchronized void clear() {
        _failures.clear();
    }

    synchronized int size() {
        return _failures.size();
    }
}
