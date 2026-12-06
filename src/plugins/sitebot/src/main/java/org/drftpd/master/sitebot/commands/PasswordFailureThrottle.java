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
 * Counts failed password checks per requester key (an IRC host, an ftp user name) and refuses
 * further checks for a while once a key has failed too often. The delay doubles with every
 * further failure. An attempt is reserved, and counted as a failure, before its password is
 * checked ({@link #reserve}); a right password gives the reservation back ({@link #succeeded}),
 * so concurrent attempts from one key cannot all slip in before the first failure is counted.
 * <p>
 * Per account it also remembers which requester keys failed recently, only to report when
 * many different requesters fail for the same account ({@link #accountFailure}). That never
 * refuses anything, so the owner of an account keeps access whatever others send.
 * <p>
 * Memory is bounded: entries without a failure for FORGET_AFTER_MILLIS are dropped when seen
 * again, and past MAX_KEYS the least recently used entries are forgotten first.
 */
final class PasswordFailureThrottle {

    // Failures allowed before checks are refused
    static final int FREE_FAILURES = 3;
    static final long FIRST_DELAY_MILLIS = 60L * 1000L;
    static final long MAX_DELAY_MILLIS = 30L * 60L * 1000L;
    // Failures are forgotten when there was none for this long
    static final long FORGET_AFTER_MILLIS = 60L * 60L * 1000L;
    static final int MAX_KEYS = 4096;
    // Distinct requesters failing for one account within FORGET_AFTER_MILLIS before it is reported
    static final int WARN_REQUESTERS = 5;
    // Requesters remembered per account
    static final int MAX_REQUESTERS_PER_ACCOUNT = 64;

    private static final class Failures {
        private int _count;
        private long _last;
        private long _refusedUntil;
    }

    private static final class AccountFailures {
        private final LinkedHashMap<String, Long> _requesters = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                return size() > MAX_REQUESTERS_PER_ACCOUNT;
            }
        };
        private boolean _hasWarned;
        private long _warned;
    }

    private final LinkedHashMap<String, Failures> _failures = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Failures> eldest) {
            return size() > MAX_KEYS;
        }
    };

    private final LinkedHashMap<String, AccountFailures> _accounts = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, AccountFailures> eldest) {
            return size() > MAX_KEYS;
        }
    };

    private Failures current(String key, long now) {
        Failures f = _failures.get(key);
        if (f != null && now - f._last > FORGET_AFTER_MILLIS) {
            _failures.remove(key);
            return null;
        }
        return f;
    }

    /**
     * @return true if password checks for key are refused at time now
     */
    synchronized boolean isRefused(String key, long now) {
        if (key == null) {
            return false;
        }
        Failures f = current(key, now);
        return f != null && now < f._refusedUntil;
    }

    /**
     * Checks and reserves one password attempt of key in a single step. The attempt counts as a
     * failure until {@link #succeeded} gives it back.
     *
     * @return false if checks for key are refused at time now (nothing is counted then)
     */
    synchronized boolean reserve(String key, long now) {
        if (key == null) {
            return true;
        }
        if (isRefused(key, now)) {
            return false;
        }
        failure(key, now);
        return true;
    }

    /**
     * Gives back the attempt reserved by {@link #reserve} once its password turned out right.
     * Earlier failures of key are kept.
     */
    synchronized void succeeded(String key, long now) {
        if (key == null) {
            return;
        }
        Failures f = current(key, now);
        if (f == null) {
            return;
        }
        f._count = Math.max(0, f._count - 1);
        f._refusedUntil = f._count >= FREE_FAILURES ? f._last + delay(f._count) : 0L;
    }

    synchronized void failure(String key, long now) {
        if (key == null) {
            return;
        }
        Failures f = current(key, now);
        if (f == null) {
            f = new Failures();
            _failures.put(key, f);
        }
        f._count++;
        f._last = now;
        if (f._count >= FREE_FAILURES) {
            f._refusedUntil = now + delay(f._count);
        }
    }

    private static long delay(int count) {
        int doublings = Math.min(count - FREE_FAILURES, 10);
        return Math.min(FIRST_DELAY_MILLIS << doublings, MAX_DELAY_MILLIS);
    }

    /**
     * Remembers that requester failed for account. Only for reporting, it never refuses anything.
     *
     * @return true, once per FORGET_AFTER_MILLIS and account, when WARN_REQUESTERS different
     * requesters failed for account within FORGET_AFTER_MILLIS
     */
    synchronized boolean accountFailure(String account, String requester, long now) {
        if (account == null || requester == null) {
            return false;
        }
        AccountFailures a = _accounts.get(account);
        if (a == null) {
            a = new AccountFailures();
            _accounts.put(account, a);
        }
        a._requesters.values().removeIf(last -> now - last > FORGET_AFTER_MILLIS);
        a._requesters.put(requester, now);
        if (a._requesters.size() >= WARN_REQUESTERS && (!a._hasWarned || now - a._warned > FORGET_AFTER_MILLIS)) {
            a._hasWarned = true;
            a._warned = now;
            return true;
        }
        return false;
    }

    synchronized void clear() {
        _failures.clear();
        _accounts.clear();
    }

    synchronized int size() {
        return _failures.size();
    }

    synchronized int accountsSize() {
        return _accounts.size();
    }
}
