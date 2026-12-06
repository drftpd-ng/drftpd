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

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public class PasswordFailureThrottleTest {

    private static final long T0 = 1_000_000_000L;

    @Test
    public void refusedOnlyAfterTheFreeFailures() {
        PasswordFailureThrottle t = new PasswordFailureThrottle();
        for (int i = 0; i < PasswordFailureThrottle.FREE_FAILURES - 1; i++) {
            t.failure("k", T0);
            assertFalse(t.isRefused("k", T0));
        }
        t.failure("k", T0);
        assertTrue(t.isRefused("k", T0));
        assertTrue(t.isRefused("k", T0 + PasswordFailureThrottle.FIRST_DELAY_MILLIS - 1));
        assertFalse(t.isRefused("k", T0 + PasswordFailureThrottle.FIRST_DELAY_MILLIS));
        assertFalse(t.isRefused("other", T0));
    }

    @Test
    public void delayDoublesAndIsCapped() {
        PasswordFailureThrottle t = new PasswordFailureThrottle();
        for (int i = 0; i < PasswordFailureThrottle.FREE_FAILURES; i++) {
            t.failure("k", T0);
        }
        long now = T0 + PasswordFailureThrottle.FIRST_DELAY_MILLIS;
        t.failure("k", now);
        assertTrue(t.isRefused("k", now + 2 * PasswordFailureThrottle.FIRST_DELAY_MILLIS - 1));
        assertFalse(t.isRefused("k", now + 2 * PasswordFailureThrottle.FIRST_DELAY_MILLIS));
        for (int i = 0; i < 20; i++) {
            t.failure("k", now);
        }
        assertFalse(t.isRefused("k", now + PasswordFailureThrottle.MAX_DELAY_MILLIS));
    }

    @Test
    public void timeForgets() {
        PasswordFailureThrottle t = new PasswordFailureThrottle();
        // two old failures are forgotten
        t.failure("j", T0);
        t.failure("j", T0);
        t.failure("j", T0 + PasswordFailureThrottle.FORGET_AFTER_MILLIS + 1);
        assertFalse(t.isRefused("j", T0 + PasswordFailureThrottle.FORGET_AFTER_MILLIS + 1));
        // a stale key is dropped when looked at
        t.failure("s", T0);
        assertFalse(t.isRefused("s", T0 + PasswordFailureThrottle.FORGET_AFTER_MILLIS + 1));
        assertFalse(t.isRefused("s", T0));
    }

    @Test
    public void memoryIsBounded() {
        PasswordFailureThrottle t = new PasswordFailureThrottle();
        for (int i = 0; i < PasswordFailureThrottle.MAX_KEYS + 100; i++) {
            t.failure("k" + i, T0);
        }
        assertEquals(PasswordFailureThrottle.MAX_KEYS, t.size());
        assertFalse(t.isRefused(null, T0));
    }

    @Test
    public void reserveIsAtomicUnderConcurrency() throws Exception {
        PasswordFailureThrottle t = new PasswordFailureThrottle();
        int threads = 32;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return t.reserve("k", T0);
                }));
            }
            start.countDown();
            int checked = 0;
            for (Future<Boolean> r : results) {
                if (r.get(30, TimeUnit.SECONDS)) {
                    checked++;
                }
            }
            // only as many passwords get checked as failures are free, however many arrive at once
            assertEquals(PasswordFailureThrottle.FREE_FAILURES, checked);
            assertTrue(t.isRefused("k", T0));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void succeededGivesOnlyItsOwnReservationBack() {
        PasswordFailureThrottle t = new PasswordFailureThrottle();
        assertTrue(t.reserve("k", T0)); // failed
        assertTrue(t.reserve("k", T0));
        t.succeeded("k", T0);
        assertFalse(t.isRefused("k", T0));
        assertTrue(t.reserve("k", T0)); // failed, 2 failures
        assertFalse(t.isRefused("k", T0));
        assertTrue(t.reserve("k", T0)); // failed, 3 failures
        assertTrue(t.isRefused("k", T0));
        assertFalse(t.reserve("k", T0));
        assertTrue(t.reserve(null, T0));
    }

    @Test
    public void accountFailureReportsOnceManyRequestersFailed() {
        PasswordFailureThrottle t = new PasswordFailureThrottle();
        for (int i = 0; i < PasswordFailureThrottle.WARN_REQUESTERS - 1; i++) {
            assertFalse(t.accountFailure("alice", "r" + i, T0));
            // the same requester again does not add up
            assertFalse(t.accountFailure("alice", "r" + i, T0));
        }
        assertTrue(t.accountFailure("alice", "r-last", T0));
        // once per window
        assertFalse(t.accountFailure("alice", "r-more", T0));
        assertFalse(t.accountFailure("bob", "r0", T0));
        // the requesters of an old window are forgotten
        long later = T0 + PasswordFailureThrottle.FORGET_AFTER_MILLIS + 1;
        assertFalse(t.accountFailure("alice", "r-new", later));
        // reporting never refuses anything
        assertFalse(t.isRefused("r-new", later));
    }

    @Test
    public void accountMemoryIsBounded() {
        PasswordFailureThrottle t = new PasswordFailureThrottle();
        for (int i = 0; i < PasswordFailureThrottle.MAX_KEYS + 100; i++) {
            t.accountFailure("u" + i, "r", T0);
        }
        assertEquals(PasswordFailureThrottle.MAX_KEYS, t.accountsSize());
        for (int i = 0; i < PasswordFailureThrottle.MAX_REQUESTERS_PER_ACCOUNT * 2; i++) {
            t.accountFailure("alice", "r" + i, T0);
        }
        assertEquals(PasswordFailureThrottle.MAX_KEYS, t.accountsSize());
    }
}
