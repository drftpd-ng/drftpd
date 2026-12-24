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
package org.drftpd.statistics.master;

import org.drftpd.master.stats.ExtendedTimedStats;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.DayOfWeek;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class StatsManagerTest {

    @Test
    public void testCreditsForFractionalRatios() {
        // Before the fix, (long) ratio * bytes turned 0.5 into 0 and 1.5 into 1
        assertEquals(500L, StatsManager.creditsForBytes(0.5f, 1000L));
        assertEquals(1500L, StatsManager.creditsForBytes(1.5f, 1000L));
        assertEquals(0L, StatsManager.creditsForBytes(0f, 1000L));
        assertEquals(3000L, StatsManager.creditsForBytes(3f, 1000L));
    }

    @Test
    public void testCreditsForLargeFilesAreExact() {
        // float multiplication would be off by hundreds of bytes here
        long size = 10_000_000_123L;
        assertEquals(size, StatsManager.creditsForBytes(1f, size));
        assertEquals(30_000_000_369L, StatsManager.creditsForBytes(3f, size));
    }

    private static Calendar at(int year, int month, int day, int hour, int firstDayOfWeek) {
        Calendar cal = Calendar.getInstance();
        cal.clear();
        cal.setFirstDayOfWeek(firstDayOfWeek);
        cal.set(year, month, day, hour, 0, 0);
        return cal;
    }

    private static long time(int year, int month, int day, int hour) {
        return at(year, month, day, hour, Calendar.SUNDAY).getTimeInMillis();
    }

    /** The periods for "now" as a calendar, which carries the first day of the week. */
    private static List<Integer> periods(long upload, Calendar now) {
        DayOfWeek first = now.getFirstDayOfWeek() == Calendar.MONDAY ? DayOfWeek.MONDAY : DayOfWeek.SUNDAY;
        return StatsManager.getPeriodsCountingUpload(upload, now.toInstant().atZone(ZoneId.systemDefault()), first);
    }

    @Test
    public void testUploadTodayCountsInAllPeriods() {
        Calendar now = at(2026, Calendar.NOVEMBER, 19, 15, Calendar.SUNDAY); // Thursday
        assertEquals(List.of(ExtendedTimedStats.P_ALL, ExtendedTimedStats.P_MONTH,
                        ExtendedTimedStats.P_WEEK, ExtendedTimedStats.P_DAY),
                periods(time(2026, Calendar.NOVEMBER, 19, 1), now));
    }

    @Test
    public void testUploadEarlierThisWeek() {
        Calendar now = at(2026, Calendar.NOVEMBER, 19, 15, Calendar.SUNDAY);
        assertEquals(List.of(ExtendedTimedStats.P_ALL, ExtendedTimedStats.P_MONTH, ExtendedTimedStats.P_WEEK),
                periods(time(2026, Calendar.NOVEMBER, 16, 12), now));
    }

    @Test
    public void testUploadEarlierThisMonth() {
        Calendar now = at(2026, Calendar.NOVEMBER, 19, 15, Calendar.SUNDAY);
        assertEquals(List.of(ExtendedTimedStats.P_ALL, ExtendedTimedStats.P_MONTH),
                periods(time(2026, Calendar.NOVEMBER, 3, 12), now));
    }

    @Test
    public void testUploadLastMonthOnlyCountsInAll() {
        Calendar now = at(2026, Calendar.NOVEMBER, 19, 15, Calendar.SUNDAY);
        assertEquals(List.of(ExtendedTimedStats.P_ALL),
                periods(time(2026, Calendar.OCTOBER, 30, 12), now));
    }

    @Test
    public void testWeekStartFollowsFirstDayOfWeek() {
        // Upload on Sunday 2026-11-15; "now" is Monday 2026-11-16
        long sunday = time(2026, Calendar.NOVEMBER, 15, 12);
        // US weeks start on Sunday: the upload is in this week
        assertEquals(List.of(ExtendedTimedStats.P_ALL, ExtendedTimedStats.P_MONTH, ExtendedTimedStats.P_WEEK),
                periods(sunday, at(2026, Calendar.NOVEMBER, 16, 9, Calendar.SUNDAY)));
        // european.cal: the week started on Monday, so the upload was in last week
        assertEquals(List.of(ExtendedTimedStats.P_ALL, ExtendedTimedStats.P_MONTH),
                periods(sunday, at(2026, Calendar.NOVEMBER, 16, 9, Calendar.MONDAY)));
    }

    private static String periods(String zone, DayOfWeek firstDayOfWeek, String upload, String now) {
        TimeZone saved = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zone));
            return StatsManager.getPeriodsCountingUpload(Instant.parse(upload).toEpochMilli(),
                    Instant.parse(now).atZone(ZoneId.systemDefault()), firstDayOfWeek).toString();
        } finally {
            TimeZone.setDefault(saved);
        }
    }

    @Test
    public void testPeriodStartsWhenMidnightChanges() {
        List<String> out = new ArrayList<>();
        // Havana 2026-11-01 has two midnights (04:00Z and 05:00Z): the day starts at the second one
        for (String upload : new String[]{"2026-11-01T03:59:59Z", "2026-11-01T04:00:00Z", "2026-11-01T04:59:59Z",
                "2026-11-01T05:00:00Z"}) {
            out.add(upload + " " + periods("America/Havana", DayOfWeek.SUNDAY, upload, "2026-11-01T12:00:00Z"));
        }
        // 2026-03-08 has no midnight, the day starts at 05:00Z
        for (String upload : new String[]{"2026-03-08T04:59:59Z", "2026-03-08T05:00:00Z"}) {
            out.add(upload + " " + periods("America/Havana", DayOfWeek.SUNDAY, upload, "2026-03-08T12:00:00Z"));
            out.add(upload + " " + periods("America/Havana", DayOfWeek.MONDAY, upload, "2026-03-12T12:00:00Z"));
        }
        assertEquals("""
                2026-11-01T03:59:59Z [0]
                2026-11-01T04:00:00Z [0]
                2026-11-01T04:59:59Z [0]
                2026-11-01T05:00:00Z [0, 1, 2, 3]
                2026-03-08T04:59:59Z [0, 1]
                2026-03-08T04:59:59Z [0, 1]
                2026-03-08T05:00:00Z [0, 1, 2, 3]
                2026-03-08T05:00:00Z [0, 1]""", String.join("\n", out));
    }
}
