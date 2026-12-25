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

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

public class RateLimiterTest {

    // The clock can start anywhere, System.nanoTime() can be negative
    private final AtomicLong _now = new AtomicLong(-5_000_000L);

    private RateLimiter limiter(int burst, long interval, int senderBurst, long senderInterval) {
        return new RateLimiter(burst, interval, senderBurst, senderInterval, _now::get);
    }

    private static int accepted(RateLimiter limiter, String sender, int requests) {
        int accepted = 0;
        for (int i = 0; i < requests; i++) {
            if (limiter.accept(sender)) {
                accepted++;
            }
        }
        return accepted;
    }

    @Test
    public void burstThenOnePerInterval() {
        RateLimiter limiter = limiter(5, 1000, 5, 1000);
        assertEquals(5, accepted(limiter, "a", 100));
        _now.addAndGet(999);
        assertFalse(limiter.accept("a"));
        _now.addAndGet(1);
        assertEquals(1, accepted(limiter, "a", 100));
        // the whole burst is back after burst * interval, and never more than that
        _now.addAndGet(5000);
        assertEquals(5, accepted(limiter, "a", 100));
        _now.addAndGet(5_000_000);
        assertEquals(5, accepted(limiter, "a", 100));
    }

    @Test
    public void oneSenderLeavesRoomForOthers() {
        RateLimiter limiter = limiter(5, 1000, 3, 10_000);
        assertEquals(3, accepted(limiter, "a", 100));
        // refused requests of a don't count for the others
        assertEquals(2, accepted(limiter, "b", 100));
        assertFalse(limiter.accept("c"));
        _now.addAndGet(1000);
        assertFalse(limiter.accept("a"));
        assertTrue(limiter.accept("c"));
    }

    @Test
    public void senderOverItsOwnLimitIsRefusedEarly() {
        RateLimiter limiter = limiter(3, 1000, 2, 10_000);
        // asking uses up nothing
        for (int i = 0; i < 10; i++) {
            assertFalse(limiter.refusesSender("a"));
        }
        assertEquals(2, accepted(limiter, "a", 2));
        assertTrue(limiter.refusesSender("a"));
        assertEquals(1, limiter.takeRefusedReport());
        // the limit of all senders is left to accept()
        assertEquals(1, accepted(limiter, "b", 1));
        assertFalse(limiter.refusesSender("b"));
        assertFalse(limiter.accept("b"));
        _now.addAndGet(10_000);
        assertFalse(limiter.refusesSender("a"));
    }

    @Test
    public void changingSendersDoNotPassTheGlobalLimit() {
        RateLimiter limiter = limiter(5, 1000, 3, 10_000);
        int accepted = 0;
        int maxSize = 0;
        // 100 seconds with 100 new senders each
        for (int i = 0; i < 10_000; i++) {
            if (limiter.accept("sender" + i)) {
                accepted++;
            }
            maxSize = Math.max(maxSize, limiter.size());
            _now.addAndGet(10);
        }
        assertEquals(5 + 99, accepted);
        // burst + senderBurst * senderInterval / interval
        assertTrue(maxSize <= 35, "remembered " + maxSize + " senders");
        // nobody is remembered for good
        _now.addAndGet(10_000);
        assertTrue(limiter.accept("last"));
        assertEquals(1, limiter.size());
    }

    @Test
    public void refusalsAreReportedOncePerInterval() {
        RateLimiter limiter = limiter(1, 3_600_000, 1, 3_600_000);
        assertTrue(limiter.accept("a"));
        int reports = 0;
        long reported = 0;
        // 10 refusals per second during 120 seconds
        for (int i = 0; i < 1200; i++) {
            assertFalse(limiter.accept("a"));
            long refused = limiter.takeRefusedReport();
            if (refused > 0) {
                reports++;
                reported += refused;
            }
            _now.addAndGet(100);
        }
        assertEquals(2, reports);
        assertEquals(601, reported);
    }
}
