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
}
