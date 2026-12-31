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
package org.drftpd.master.cron;

import org.drftpd.master.util.CalendarUtils;
import org.drftpd.master.tests.EmptyMainConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Field;
import java.time.ZonedDateTime;
import java.time.ZoneId;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Pins which reset is fired for which instant, around DST changes (also at midnight), month and year starts.
 */
@ExtendWith(EmptyMainConfig.class)
public class TimeManagerPinningTest {

    /** Records every event, the plain hourly ones only near the interesting times. */
    static class Recorder implements TimeEventInterface {
        final List<String> events = new ArrayList<>();

        private void add(String name, Date d) {
            events.add(name + " " + d.toInstant());
        }

        public void resetHour(Date d) { add("H", d); }

        public void resetDay(Date d) { add("D", d); }

        public void resetWeek(Date d) { add("W", d); }

        public void resetMonth(Date d) { add("M", d); }

        public void resetYear(Date d) { add("Y", d); }
    }

    private interface Run {
        void run(TimeManager tm);
    }

    private static String record(String zone, Locale locale, Run run) {
        TimeZone savedZone = TimeZone.getDefault();
        Locale savedLocale = Locale.getDefault(Locale.Category.FORMAT);
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zone));
            Locale.setDefault(Locale.Category.FORMAT, locale);
            TimeManager tm = newTimeManager("2099-01-01T00:00:00Z");
            Recorder recorder = new Recorder();
            tm.addTimeEvent(recorder);
            run.run(tm);
            return zone + " " + locale + ": " + String.join(", ", recorder.events);
        } finally {
            TimeZone.setDefault(savedZone);
            Locale.setDefault(Locale.Category.FORMAT, savedLocale);
        }
    }

    private static ZonedDateTime time(String instant) {
        return Instant.parse(instant).atZone(ZoneId.systemDefault());
    }

    private static TimeManager newTimeManager(String instant) {
        return new TimeManager(time(instant));
    }

    private static void between(TimeManager tm, String from, String to) {
        tm.processTimeEventsBetweenDates(Instant.parse(from), Instant.parse(to));
    }

    private static void processHour(TimeManager tm, String instant) {
        tm.processHour(time(instant));
    }

    @Test
    public void resetsAroundDstAndBoundaries() {
        List<String> out = new ArrayList<>();
        // Paris spring forward and fall back
        out.add(record("Europe/Paris", Locale.US, tm -> between(tm, "2026-03-28T22:15:00Z", "2026-03-29T03:15:00Z")));
        out.add(record("Europe/Paris", Locale.US, tm -> between(tm, "2026-10-24T22:15:00Z", "2026-10-25T03:15:00Z")));
        out.add(record("America/New_York", Locale.US, tm -> between(tm, "2026-11-01T03:15:00Z", "2026-11-01T08:15:00Z")));
        // Havana changes at midnight: once without a 00:00, once with two. 2020, because JDK releases
        // have different rules for the autumn of 2026
        out.add(record("America/Havana", Locale.US, tm -> between(tm, "2026-03-08T03:15:00Z", "2026-03-08T07:15:00Z")));
        out.add(record("America/Havana", Locale.US, tm -> between(tm, "2020-11-01T02:15:00Z", "2020-11-01T07:15:00Z")));
        // half hour DST shift
        out.add(record("Australia/Lord_Howe", Locale.US, tm -> between(tm, "2026-10-03T13:45:00Z", "2026-10-03T17:45:00Z")));
        // week, month and year start, weeks starting on Sunday (US) and Monday (France)
        for (Locale locale : new Locale[]{Locale.US, Locale.FRANCE}) {
            out.add(record("UTC", locale, tm -> {
                between(tm, "2027-01-02T23:00:00Z", "2027-01-03T00:00:00Z");
                between(tm, "2027-01-03T23:00:00Z", "2027-01-04T00:00:00Z");
                between(tm, "2026-12-31T23:00:00Z", "2027-01-01T00:00:00Z");
                between(tm, "2027-01-31T23:00:00Z", "2027-02-01T00:00:00Z");
            }));
        }
        assertEquals("""
                Europe/Paris en_US: H 2026-03-28T22:00:00Z, W 2026-03-28T23:00:00Z, D 2026-03-28T23:00:00Z, H 2026-03-29T00:00:00Z, H 2026-03-29T01:00:00Z, H 2026-03-29T02:00:00Z, H 2026-03-29T03:00:00Z
                Europe/Paris en_US: W 2026-10-24T22:00:00Z, D 2026-10-24T22:00:00Z, H 2026-10-24T23:00:00Z, H 2026-10-25T01:00:00Z, H 2026-10-25T01:00:00Z, H 2026-10-25T02:00:00Z, H 2026-10-25T03:00:00Z
                America/New_York en_US: H 2026-11-01T03:00:00Z, W 2026-11-01T04:00:00Z, M 2026-11-01T04:00:00Z, H 2026-11-01T06:00:00Z, H 2026-11-01T06:00:00Z, H 2026-11-01T07:00:00Z, H 2026-11-01T08:00:00Z
                America/Havana en_US: H 2026-03-08T03:00:00Z, H 2026-03-08T04:00:00Z, H 2026-03-08T05:00:00Z, H 2026-03-08T06:00:00Z, H 2026-03-08T07:00:00Z
                America/Havana en_US: H 2020-11-01T02:00:00Z, H 2020-11-01T03:00:00Z, W 2020-11-01T05:00:00Z, M 2020-11-01T05:00:00Z, W 2020-11-01T05:00:00Z, M 2020-11-01T05:00:00Z, H 2020-11-01T06:00:00Z, H 2020-11-01T07:00:00Z
                Australia/Lord_Howe en_US: W 2026-10-03T13:30:00Z, D 2026-10-03T13:30:00Z, H 2026-10-03T14:30:00Z, H 2026-10-03T15:30:00Z, H 2026-10-03T16:00:00Z, H 2026-10-03T17:00:00Z
                UTC en_US: H 2027-01-02T23:00:00Z, W 2027-01-03T00:00:00Z, D 2027-01-03T00:00:00Z, H 2027-01-03T23:00:00Z, D 2027-01-04T00:00:00Z, H 2026-12-31T23:00:00Z, Y 2027-01-01T00:00:00Z, H 2027-01-31T23:00:00Z, M 2027-02-01T00:00:00Z
                UTC fr_FR: H 2027-01-02T23:00:00Z, D 2027-01-03T00:00:00Z, H 2027-01-03T23:00:00Z, W 2027-01-04T00:00:00Z, D 2027-01-04T00:00:00Z, H 2026-12-31T23:00:00Z, Y 2027-01-01T00:00:00Z, H 2027-01-31T23:00:00Z, W 2027-02-01T00:00:00Z, M 2027-02-01T00:00:00Z""", String.join("\n", out));
    }

    /** The hours given to processHour by a timer that last ran at <tt>starts[0]</tt>. */
    private static String hourly(String zone, String... starts) throws ReflectiveOperationException {
        TimeZone savedZone = TimeZone.getDefault();
        Locale savedLocale = Locale.getDefault(Locale.Category.FORMAT);
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zone));
            // Weeks start on Monday
            Locale.setDefault(Locale.Category.FORMAT, Locale.FRANCE);
            // Made for a day far ahead, so its real timer does not run during the test, then moved to a past
            // year: the DST rules of coming years can change with the JDK
            TimeManager tm = newTimeManager("2099-01-01T00:00:00Z");
            Field lastHourReset = TimeManager.class.getDeclaredField("_lastHourReset");
            lastHourReset.setAccessible(true);
            lastHourReset.setLong(tm, CalendarUtils.startOfHour(time(starts[0] + ":00:00Z")).toInstant().toEpochMilli());
            Recorder recorder = new Recorder();
            tm.addTimeEvent(recorder);
            for (String hour : starts) {
                processHour(tm, hour + ":00:05Z");
                recorder.events.add("|");
            }
            return zone + " " + String.join(", ", recorder.events);
        } finally {
            TimeZone.setDefault(savedZone);
            Locale.setDefault(Locale.Category.FORMAT, savedLocale);
        }
    }

    @Test
    public void hourlyTimerAroundDst() throws ReflectiveOperationException {
        List<String> out = new ArrayList<>();
        out.add(hourly("Europe/Paris", "2019-10-26T22", "2019-10-26T23", "2019-10-27T00", "2019-10-27T01",
                "2019-10-27T02", "2019-10-27T03"));
        out.add(hourly("America/Havana", "2019-11-03T02", "2019-11-03T03", "2019-11-03T04", "2019-11-03T05",
                "2019-11-03T06"));
        out.add(hourly("Australia/Lord_Howe", "2019-10-05T13", "2019-10-05T14", "2019-10-05T15",
                "2019-10-05T16"));
        assertEquals("""
                Europe/Paris |, H 2019-10-26T23:00:00Z, |, H 2019-10-27T01:00:00Z, H 2019-10-27T01:00:00Z, |, |, H 2019-10-27T02:00:00Z, |, H 2019-10-27T03:00:00Z, |
                America/Havana |, H 2019-11-03T03:00:00Z, |, D 2019-11-03T05:00:00Z, D 2019-11-03T05:00:00Z, |, |, H 2019-11-03T06:00:00Z, |
                Australia/Lord_Howe |, D 2019-10-05T13:30:00Z, |, H 2019-10-05T14:30:00Z, |, H 2019-10-05T15:30:00Z, |""", String.join("\n", out));
    }
}
