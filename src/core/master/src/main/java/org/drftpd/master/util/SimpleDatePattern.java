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

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * A date pattern in {@link SimpleDateFormat} syntax, for the places where that syntax is the contract: patterns
 * written by the site admin (<tt>x.dated</tt>, <tt>request.dateformat</tt>, autonuke and archive date patterns) and
 * the leniently parsed dates users type (<tt>SITE SETEXPIRE</tt>, <tt>SITE CHANGE created</tt>,
 * <tt>SITE FIND -age</tt>). {@link java.time.format.DateTimeFormatter} gives several pattern letters another
 * meaning (<tt>u</tt>, <tt>S</tt>, <tt>E</tt>...), lacks others and parses differently, so translating would
 * change directory names on existing sites. Fixed patterns of our own use {@link LegacyDateTimeFormatter}.
 * <p>
 * Immutable and thread-safe: the wrapped format is copied for every use. Like a new SimpleDateFormat, an
 * instance keeps the default locale and time zone of the moment it was created.
 */
public final class SimpleDatePattern {

    private final SimpleDateFormat _format;

    private SimpleDatePattern(SimpleDateFormat format) {
        _format = format;
    }

    /**
     * @throws IllegalArgumentException if the pattern is invalid
     */
    public static SimpleDatePattern of(String pattern) {
        return new SimpleDatePattern(new SimpleDateFormat(pattern));
    }

    /**
     * @throws IllegalArgumentException if the pattern is invalid
     */
    public static SimpleDatePattern of(String pattern, Locale locale) {
        return new SimpleDatePattern(new SimpleDateFormat(pattern, locale));
    }

    /**
     * Like {@link #of(String, Locale)} with ISO 8601 weeks whatever the locale says: weeks start on Monday and
     * week 1 is the first week with at least 4 days in the new year.
     */
    public static SimpleDatePattern withIsoWeeks(String pattern, Locale locale) {
        SimpleDateFormat format = new SimpleDateFormat(pattern, locale);
        Calendar calendar = Calendar.getInstance(format.getTimeZone(), locale);
        calendar.setFirstDayOfWeek(Calendar.MONDAY);
        calendar.setMinimalDaysInFirstWeek(4);
        format.setCalendar(calendar);
        return new SimpleDatePattern(format);
    }

    /**
     * @return the same pattern, locale and week rules in another time zone
     */
    public SimpleDatePattern withZone(ZoneId zone) {
        SimpleDateFormat format = toSimpleDateFormat();
        format.setTimeZone(TimeZone.getTimeZone(zone));
        return new SimpleDatePattern(format);
    }

    public String format(Instant instant) {
        return toSimpleDateFormat().format(Date.from(instant));
    }

    /**
     * Parses the start of the text, leniently: out of range fields roll over and text after the date is ignored.
     */
    public Instant parse(String text) throws ParseException {
        return toSimpleDateFormat().parse(text).toInstant();
    }

    /**
     * @return the first day of the week used by the week fields of the pattern
     */
    public DayOfWeek firstDayOfWeek() {
        // Calendar counts from SUNDAY = 1, DayOfWeek from MONDAY = 1
        return DayOfWeek.SUNDAY.plus(_format.getCalendar().getFirstDayOfWeek() - Calendar.SUNDAY);
    }

    /**
     * @return a private copy, for code that needs the SimpleDateFormat itself
     */
    public SimpleDateFormat toSimpleDateFormat() {
        return (SimpleDateFormat) _format.clone();
    }
}
