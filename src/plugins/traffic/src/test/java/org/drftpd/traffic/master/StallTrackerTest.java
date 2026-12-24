package org.drftpd.traffic.master;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StallTrackerTest {

    @Test
    void stallsOnceWhenNoByteMoves() {
        StallTracker t = new StallTracker();
        assertFalse(t.stalled("a", 100, 0, 10_000, 0));
        assertFalse(t.stalled("a", 100, 9_999, 10_000, 0));
        assertTrue(t.stalled("a", 100, 10_000, 10_000, 0));
        assertFalse(t.stalled("a", 100, 30_000, 10_000, 0), "only once per transfer");
    }

    @Test
    void progressRestartsTheClock() {
        StallTracker t = new StallTracker();
        assertFalse(t.stalled("a", 0, 0, 10_000, 0));
        assertFalse(t.stalled("a", 1, 9_000, 10_000, 0));
        assertFalse(t.stalled("a", 1, 18_000, 10_000, 0));
        assertTrue(t.stalled("a", 1, 19_000, 10_000, 0));
    }

    @Test
    void graceDoesNotCount() {
        StallTracker t = new StallTracker();
        assertFalse(t.stalled("a", 0, 0, 10_000, 30_000));
        assertFalse(t.stalled("a", 0, 39_999, 10_000, 30_000));
        assertTrue(t.stalled("a", 0, 40_000, 10_000, 30_000));
    }

    @Test
    void endedTransfersAreForgotten() {
        StallTracker t = new StallTracker();
        t.stalled("a", 0, 0, 10_000, 0);
        t.stalled("b", 0, 0, 10_000, 0);
        t.retain(Set.of("b"));
        assertEquals(1, t.size());
        assertFalse(t.stalled("a", 0, 20_000, 10_000, 0), "a new transfer under the same key starts over");
    }
}
