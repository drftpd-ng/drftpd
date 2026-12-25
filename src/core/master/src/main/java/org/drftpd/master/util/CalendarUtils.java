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
package org.drftpd.master.util;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.WeekFields;
import java.util.Locale;

/**
 * Start of the current hour, day... with the choice the hourly resets always made when a local time exists twice
 * (end of DST): the later one. A local time skipped by DST moves forward by the length of the gap.
 */
public final class CalendarUtils {

    private CalendarUtils() {
    }

    /**
     * @return the start of the hour of <tt>time</tt>
     */
    public static ZonedDateTime startOfHour(ZonedDateTime time) {
        return time.truncatedTo(ChronoUnit.HOURS).withLaterOffsetAtOverlap();
    }

    /**
     * @return the start of the day, in the zone of <tt>time</tt>
     */
    public static ZonedDateTime startOfDay(LocalDate day, ZonedDateTime time) {
        return day.atStartOfDay().atZone(time.getZone()).withLaterOffsetAtOverlap();
    }

    /**
     * @return the first day of the week of the default format locale, what the resets use without european.cal
     */
    public static DayOfWeek defaultFirstDayOfWeek() {
        return WeekFields.of(Locale.getDefault(Locale.Category.FORMAT)).getFirstDayOfWeek();
    }
}
