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
package org.drftpd.raceleader.master;

import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class NewLeaderThresholdsTest {

    private static final long MB = 1024L * 1024L;

    @Test
    public void defaultsReproduceOldBehaviour() {
        NewLeaderThresholds t = NewLeaderThresholds.fromProperties(new Properties());
        assertEquals(1800000L, t.getExpireMillis());
        // every change of leader is announced, whoever has more files
        for (int files = 0; files <= 10; files++) {
            for (int prev = 0; prev <= 10; prev++) {
                assertTrue(t.leaderChangeAllowed(files, 0L, prev));
            }
        }
    }

    @Test
    public void expire() {
        Properties p = new Properties();
        p.setProperty("newleader.expire", "10");
        assertEquals(600000L, NewLeaderThresholds.fromProperties(p).getExpireMillis());
        p.setProperty("newleader.expire", "0");
        assertEquals(1800000L, NewLeaderThresholds.fromProperties(p).getExpireMillis());
        p.setProperty("newleader.expire", "x");
        assertEquals(1800000L, NewLeaderThresholds.fromProperties(p).getExpireMillis());
    }

    @Test
    public void filesAhead() {
        Properties p = new Properties();
        p.setProperty("newleader.files.ahead", "2");
        NewLeaderThresholds t = NewLeaderThresholds.fromProperties(p);
        assertFalse(t.leaderChangeAllowed(5, 0L, 5));
        assertFalse(t.leaderChangeAllowed(6, 0L, 5));
        assertTrue(t.leaderChangeAllowed(7, 0L, 5));
        assertTrue(t.leaderChangeAllowed(2, 0L, 0));
    }

    @Test
    public void minSizeInMb() {
        Properties p = new Properties();
        p.setProperty("newleader.min.size", "50");
        NewLeaderThresholds t = NewLeaderThresholds.fromProperties(p);
        assertFalse(t.leaderChangeAllowed(3, 50 * MB - 1, 1));
        assertTrue(t.leaderChangeAllowed(3, 50 * MB, 1));
    }
}
