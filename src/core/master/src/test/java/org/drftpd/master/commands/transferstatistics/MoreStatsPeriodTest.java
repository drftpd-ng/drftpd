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
package org.drftpd.master.commands.transferstatistics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class MoreStatsPeriodTest {

    @Test
    public void getPeriodIsCaseInsensitive() {
        assertEquals(MoreStats.PERIOD_DAILY, MoreStats.getPeriod("DAY"));
        assertEquals(MoreStats.PERIOD_DAILY, MoreStats.getPeriod("day"));
        assertEquals(MoreStats.PERIOD_WEEKLY, MoreStats.getPeriod("wk"));
        assertEquals(MoreStats.PERIOD_MONTHLY, MoreStats.getPeriod("Month"));
        assertEquals(MoreStats.PERIOD_ALL, MoreStats.getPeriod("al"));
        assertEquals(MoreStats.PERIOD_ALL, MoreStats.getPeriod("AL"));
    }

    @Test
    public void periodsAsPassedByDoGroupStats() {
        // doGroupStats lowercases the command ("GDAYUP" -> "dayup") and strips the UP/DN suffix.
        assertEquals(MoreStats.PERIOD_DAILY, MoreStats.getPeriod("dayup".substring(0, "dayup".length() - 2)));
        assertEquals(MoreStats.PERIOD_WEEKLY, MoreStats.getPeriod("wkdn".substring(0, "wkdn".length() - 2)));
        assertEquals(MoreStats.PERIOD_MONTHLY, MoreStats.getPeriod("monthup".substring(0, "monthup".length() - 2)));
    }
}
