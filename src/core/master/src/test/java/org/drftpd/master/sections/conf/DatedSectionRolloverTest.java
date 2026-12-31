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
package org.drftpd.master.sections.conf;

import org.drftpd.master.cron.TimeManager;
import org.drftpd.master.tests.EmptyMainConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Drives DatedSection through TimeManager.processTimeEventsBetweenDates, the way the hourly timer does,
 * and records when the section rolls.
 */
@ExtendWith(EmptyMainConfig.class)
public class DatedSectionRolloverTest {

    /** Records the roll-overs instead of touching the virtual file system. */
    static class RecordingSection extends DatedSection {
        final List<Date> rolls = new ArrayList<>();

        RecordingSection(String datePattern) {
            super(1, props(datePattern));
        }

        @Override
        public void processNewDate(Date d) {
            rolls.add(d);
        }
    }

    private static Properties props(String datePattern) {
        Properties p = new Properties();
        p.setProperty("1.name", "TEST");
        p.setProperty("1.path", "/TEST");
        p.setProperty("1.dated", datePattern);
        p.setProperty("1.now", "");
        return p;
    }

    private static Date at(int year, int month, int day, int hour) {
        Calendar cal = Calendar.getInstance();
        cal.clear();
        cal.set(year, month, day, hour, 0, 0);
        return cal.getTime();
    }

    private static List<Date> rolls(String pattern, Date from, Date to) {
        RecordingSection section = new RecordingSection(pattern);
        TimeManager tm = new TimeManager(ZonedDateTime.now());
        tm.addTimeEvent(section);
        tm.processTimeEventsBetweenDates(from.toInstant(), to.toInstant());
        return section.rolls;
    }

    private static List<Date> dates(Date... dates) {
        return List.of(dates);
    }

    // Characterization: these roll-overs happened before and must keep happening, once each.

    @Test
    public void hourlyRollsEveryHour() {
        assertEquals(dates(at(2026, Calendar.DECEMBER, 3, 10), at(2026, Calendar.DECEMBER, 3, 11),
                at(2026, Calendar.DECEMBER, 3, 12)),
                rolls("yyyyMMddHH", at(2026, Calendar.DECEMBER, 3, 10), at(2026, Calendar.DECEMBER, 3, 12)));
    }

    @Test
    public void dailyRollsAtMidnight() {
        assertEquals(dates(at(2026, Calendar.DECEMBER, 4, 0), at(2026, Calendar.DECEMBER, 5, 0)),
                rolls("yyyyMMdd", at(2026, Calendar.DECEMBER, 3, 1), at(2026, Calendar.DECEMBER, 5, 0)));
    }

    @Test
    public void weeklyRollsOnceAWeek() {
        List<Date> rolls = rolls("YYYY-ww", at(2026, Calendar.DECEMBER, 1, 1), at(2026, Calendar.DECEMBER, 8, 0));
        assertEquals(1, rolls.size());
        Calendar cal = Calendar.getInstance();
        cal.setTime(rolls.get(0));
        assertEquals(0, cal.get(Calendar.HOUR_OF_DAY));
        assertEquals(cal.getFirstDayOfWeek(), cal.get(Calendar.DAY_OF_WEEK));
    }

    @Test
    public void monthlyRollsOnTheFirstOfTheMonth() {
        assertEquals(dates(at(2026, Calendar.DECEMBER, 1, 0)),
                rolls("yyyy-MM", at(2026, Calendar.NOVEMBER, 30, 20), at(2026, Calendar.DECEMBER, 2, 0)));
    }

    @Test
    public void yearlyRollsOnJanuaryFirst() {
        assertEquals(dates(at(2027, Calendar.JANUARY, 1, 0)),
                rolls("yyyy", at(2026, Calendar.NOVEMBER, 30, 20), at(2027, Calendar.JANUARY, 2, 0)));
    }

    @Test
    public void halfDayStillRollsAtMidday() {
        List<Date> rolls = rolls("yyyyMMdda", at(2026, Calendar.DECEMBER, 3, 11), at(2026, Calendar.DECEMBER, 3, 13));
        assertEquals(dates(at(2026, Calendar.DECEMBER, 3, 12)), rolls);
    }

    // Changes: HALF_DAY also rolls at midnight, boundaries roll once.

    @Test
    public void halfDayRollsAtMiddayAndMidnight() {
        assertEquals(dates(at(2026, Calendar.DECEMBER, 3, 12), at(2026, Calendar.DECEMBER, 4, 0),
                at(2026, Calendar.DECEMBER, 4, 12)),
                rolls("yyyyMMdda", at(2026, Calendar.DECEMBER, 3, 11), at(2026, Calendar.DECEMBER, 4, 13)));
    }

    @Test
    public void halfDayRollsAtMidnightOfAMonthAndYearStart() {
        assertEquals(dates(at(2026, Calendar.DECEMBER, 1, 0)),
                rolls("yyyyMMdda", at(2026, Calendar.NOVEMBER, 30, 13), at(2026, Calendar.DECEMBER, 1, 1)));
        assertEquals(dates(at(2027, Calendar.JANUARY, 1, 0)),
                rolls("yyyyMMdda", at(2026, Calendar.DECEMBER, 31, 13), at(2027, Calendar.JANUARY, 1, 1)));
    }

    @Test
    public void dailyRollsOnceAtMonthStart() {
        // resetMonth used to call resetDay twice
        assertEquals(dates(at(2026, Calendar.DECEMBER, 1, 0)),
                rolls("yyyyMMdd", at(2026, Calendar.NOVEMBER, 30, 22), at(2026, Calendar.DECEMBER, 1, 1)));
    }

    @Test
    public void hourlyRollsOnceAtMonthAndYearStart() {
        assertEquals(dates(at(2026, Calendar.NOVEMBER, 30, 23), at(2026, Calendar.DECEMBER, 1, 0),
                at(2026, Calendar.DECEMBER, 1, 1)),
                rolls("yyyyMMddHH", at(2026, Calendar.NOVEMBER, 30, 23), at(2026, Calendar.DECEMBER, 1, 1)));
        assertEquals(dates(at(2026, Calendar.DECEMBER, 31, 23), at(2027, Calendar.JANUARY, 1, 0),
                at(2027, Calendar.JANUARY, 1, 1)),
                rolls("yyyyMMddHH", at(2026, Calendar.DECEMBER, 31, 23), at(2027, Calendar.JANUARY, 1, 1)));
    }

    @Test
    public void dailyAndMonthlyRollOnceAtYearStart() {
        assertEquals(dates(at(2027, Calendar.JANUARY, 1, 0)),
                rolls("yyyyMMdd", at(2026, Calendar.DECEMBER, 31, 22), at(2027, Calendar.JANUARY, 1, 1)));
        assertEquals(dates(at(2027, Calendar.JANUARY, 1, 0)),
                rolls("yyyy-MM", at(2026, Calendar.DECEMBER, 31, 22), at(2027, Calendar.JANUARY, 1, 1)));
    }
}
