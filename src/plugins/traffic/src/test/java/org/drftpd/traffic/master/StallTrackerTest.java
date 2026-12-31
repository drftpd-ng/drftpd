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

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StallTrackerTest {

    private static final long SECOND = 1_000_000_000L;

    private final StallTracker _tracker = new StallTracker();

    /* the report of the slave after this many seconds of the transfer, seen by the master at the same time */
    private boolean report(long second, long bytes, long graceSeconds) {
        return _tracker.stalled("a", bytes, second * 1000, second * SECOND, 10_000, graceSeconds * 1000);
    }

    @Test
    void reportsWithoutANewByteAreAStall() {
        for (int second = 0; second < 10; second++) {
            assertFalse(report(second, 100, 0), "second " + second);
        }
        assertTrue(report(10, 100, 0));
        _tracker.acted("a");
        assertFalse(report(11, 100, 0), "only once");
    }

    @Test
    void itStaysStalledUntilSomethingIsDone() {
        for (int second = 0; second <= 10; second++) {
            report(second, 100, 0);
        }
        // the release was not complete enough to act yet
        assertTrue(report(11, 100, 0));
    }

    @Test
    void progressRestartsTheClock() {
        for (int second = 0; second <= 9; second++) {
            report(second, 100, 0);
        }
        assertFalse(report(10, 101, 0));
        for (int second = 11; second < 20; second++) {
            assertFalse(report(second, 101, 0), "second " + second);
        }
        assertTrue(report(20, 101, 0));
    }

    @Test
    void withoutANewReportNoTimeIsCounted() {
        report(0, 100, 0);
        report(1, 100, 0);
        // a hung link to the slave, a slave busy with a large buffer, or no data connection yet
        for (int second = 2; second < 100; second++) {
            assertFalse(_tracker.stalled("a", 100, 1000, second * SECOND, 10_000, 0));
        }
        // and the report which ends such a gap says nothing about it
        assertFalse(report(100, 100, 0));
        for (int second = 101; second < 106; second++) {
            assertFalse(report(second, 100, 0), "second " + second);
        }
        assertTrue(report(106, 100, 0));
    }

    @Test
    void theElapsedTimeOfTheListenerIsNotCounted() {
        // before the transfer starts a status carries the time since 1970
        _tracker.stalled("a", 0, 1_700_000_000_000L, 0, 10_000, 0);
        assertFalse(report(1, 0, 0));
        for (int second = 2; second < 11; second++) {
            assertFalse(report(second, 0, 0), "second " + second);
        }
        assertTrue(report(11, 0, 0));
    }

    @Test
    void graceDoesNotCount() {
        for (int second = 0; second < 40; second++) {
            assertFalse(report(second, 0, 30), "second " + second);
        }
        assertTrue(report(40, 0, 30));
    }

    @Test
    void endedTransfersAreForgotten() {
        _tracker.stalled("a", 0, 0, 0, 10_000, 0);
        _tracker.stalled("b", 0, 0, 0, 10_000, 0);
        _tracker.retain(Set.of("b"));
        assertEquals(1, _tracker.size());
    }
}
