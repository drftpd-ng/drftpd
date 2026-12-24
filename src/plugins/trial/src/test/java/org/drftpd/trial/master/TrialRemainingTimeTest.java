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
package org.drftpd.trial.master;

import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Pins the "time left" of a trial period, also around DST changes and month, week and year ends. */
public class TrialRemainingTimeTest {

    private static String remaining(String zone, Locale locale, boolean euro, int period, String instant) {
        TimeZone saved = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zone));
            DayOfWeek first = euro ? DayOfWeek.MONDAY : WeekFields.of(locale).getFirstDayOfWeek();
            return TrialType.remainingTime(Instant.parse(instant).atZone(ZoneId.systemDefault()), first, period);
        } finally {
            TimeZone.setDefault(saved);
        }
    }

    @Test
    public void remainingTimes() {
        String[][] cases = {
                {"UTC", "2026-11-19T15:30:00.500Z"}, {"UTC", "2026-12-31T23:59:30Z"},
                {"Europe/Paris", "2026-03-28T10:00:00Z"}, {"Europe/Paris", "2026-10-24T22:30:00Z"},
                {"America/Havana", "2026-03-07T12:00:00Z"}, {"America/Havana", "2026-10-31T12:00:00Z"},
                {"America/Havana", "2026-10-01T12:00:00Z"}, {"America/Asuncion", "2023-10-01T08:00:00Z"}};
        List<String> out = new ArrayList<>();
        for (String[] c : cases) {
            for (boolean euro : new boolean[]{false, true}) {
                List<String> line = new ArrayList<>();
                for (int period = 0; period <= 3; period++) {
                    line.add(remaining(c[0], Locale.US, euro, period, c[1]));
                }
                out.add(c[0] + " " + c[1] + " " + euro + " " + String.join("|", line));
            }
        }
        assertEquals("""
                UTC 2026-11-19T15:30:00.500Z false -55800 Seconds|11 Days|2 Days|8 Hours
                UTC 2026-11-19T15:30:00.500Z true -55800 Seconds|11 Days|3 Days|8 Hours
                UTC 2026-12-31T23:59:30Z false -86370 Seconds|30 Seconds|2 Days|30 Seconds
                UTC 2026-12-31T23:59:30Z true -86370 Seconds|30 Seconds|3 Days|30 Seconds
                Europe/Paris 2026-03-28T10:00:00Z false -39600 Seconds|3 Days|13 Hours|13 Hours
                Europe/Paris 2026-03-28T10:00:00Z true -39600 Seconds|3 Days|1 Days|13 Hours
                Europe/Paris 2026-10-24T22:30:00Z false -1800 Seconds|7 Days|7 Days|1 Days
                Europe/Paris 2026-10-24T22:30:00Z true -1800 Seconds|7 Days|1 Days|1 Days
                America/Havana 2026-03-07T12:00:00Z false -25200 Seconds|24 Days|17 Hours|17 Hours
                America/Havana 2026-03-07T12:00:00Z true -25200 Seconds|24 Days|1 Days|17 Hours
                America/Havana 2026-10-31T12:00:00Z false -28800 Seconds|17 Hours|16 Hours|16 Hours
                America/Havana 2026-10-31T12:00:00Z true -28800 Seconds|17 Hours|1 Days|16 Hours
                America/Havana 2026-10-01T12:00:00Z false -28800 Seconds|30 Days|2 Days|16 Hours
                America/Havana 2026-10-01T12:00:00Z true -28800 Seconds|30 Days|3 Days|16 Hours
                America/Asuncion 2023-10-01T08:00:00Z false -14400 Seconds|30 Days|6 Days|20 Hours
                America/Asuncion 2023-10-01T08:00:00Z true -14400 Seconds|30 Days|19 Hours|20 Hours""", String.join("\n", out));
    }
}
