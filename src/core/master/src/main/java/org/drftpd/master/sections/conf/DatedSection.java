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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.util.PropertyHelper;
import org.drftpd.master.cron.TimeEventInterface;
import org.drftpd.master.cron.TimeManager;
import org.drftpd.master.util.CalendarUtils;
import org.drftpd.master.util.SimpleDatePattern;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.LinkHandle;
import org.drftpd.master.vfs.ObjectNotValidException;
import org.drftpd.slave.exceptions.FileExistsException;

import java.io.FileNotFoundException;
import java.text.SimpleDateFormat;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.Date;
import java.util.Locale;
import java.util.Properties;

/**
 * @author mog
 * @version $Id$
 */
public class DatedSection extends PlainSection implements TimeEventInterface {
    // The code assumes that the following constants are in a increasing sequence.
    protected static final int TOP_OF_TROUBLE = -1;
    protected static final int TOP_OF_MINUTE = 0;
    protected static final int TOP_OF_HOUR = 1;
    protected static final int HALF_DAY = 2;
    protected static final int TOP_OF_DAY = 3;
    protected static final int TOP_OF_WEEK = 4;
    protected static final int TOP_OF_MONTH = 5;
    protected static final int TOP_OF_YEAR = 6;

    // Only used to detect the roll over period
    private static final ZoneId GMT = ZoneId.of("GMT");

    private static final Logger logger = LogManager.getLogger(DatedSection.class);

    private final SimpleDatePattern _dateFormat;

    private final String _now;

    /** How often the section rolls over, one of the TOP_OF_* and HALF_DAY constants. */
    private final int _type;

    public DatedSection(int i, Properties p) {
        super(i, p);
        _now = PropertyHelper.getProperty(p, i + ".now");
        boolean europeanCalendar = TimeManager.isEuropeanCalendarEnabled();
        _dateFormat = createDateFormat(PropertyHelper.getProperty(p, i + ".dated"), Locale.getDefault(),
                europeanCalendar);

        _type = computeCheckPeriod();
        printPeriodicity(_type);
        DayOfWeek firstDayOfWeek = europeanCalendar ? DayOfWeek.MONDAY : CalendarUtils.defaultFirstDayOfWeek();
        // Evaluated whatever the log level: a pattern without any date letter fails here
        ZonedDateTime nextRoll = nextRoll(_type, ZonedDateTime.now(), firstDayOfWeek);
        logger.debug("Configured to roll at {}", nextRoll);
        // Registered with the TimeManager by SectionManager, which replaces the registrations on reload
    }

    /**
     * Creates the formatter used for the dated directory names.
     * <p>
     * TimeManager fires resetWeek on Monday when <tt>european.cal=true</tt>, but week-based patterns
     * such as <tt>YYYY-ww</tt> are formatted with the calendar of the formatter. With the default
     * (e.g. US) locale that calendar starts weeks on Sunday, so the week number changed on Sunday and
     * the current directory of the section pointed at a week directory that was not created until
     * Monday (#325). For a European calendar we therefore format with ISO 8601 weeks.
     *
     * @param pattern           the <tt>x.dated</tt> pattern from the section configuration
     * @param locale            the locale to format with
     * @param europeanCalendar  whether <tt>european.cal</tt> is enabled
     */
    static SimpleDatePattern createDateFormat(String pattern, Locale locale, boolean europeanCalendar) {
        return europeanCalendar ? SimpleDatePattern.withIsoWeeks(pattern, locale)
                : SimpleDatePattern.of(pattern, locale);
    }

    public DirectoryHandle getCurrentDirectory() {
        String dateDirPath = _dateFormat.format(Instant.now());
        return getBaseDirectory().getNonExistentDirectoryHandle(dateDirPath);
    }

    // This method computes the roll over period by looping over the
    // periods, starting with the shortest, and stopping when the r0 is
    // different from from r1, where r0 is the epoch formatted according
    // the datePattern (supplied by the user) and r1 is the
    // epoch+nextMillis(i) formatted according to datePattern. All date
    // formatting is done in GMT and not local format because the test
    // logic is based on comparisons relative to 1970-01-01 00:00:00
    // GMT (the epoch).
    int computeCheckPeriod() {
        return computeCheckPeriod(_dateFormat);
    }

    static int computeCheckPeriod(SimpleDatePattern dateFormat) {
        // do all date formatting in GMT
        SimpleDatePattern gmtFormat = dateFormat.withZone(GMT);
        // set date to 1970-01-01 00:00:00 GMT
        ZonedDateTime epoch = Instant.EPOCH.atZone(GMT);
        String r0 = gmtFormat.format(epoch.toInstant());
        for (int i = TOP_OF_MINUTE; i <= TOP_OF_YEAR; i++) {
            // Use the same week rules as the formatter, otherwise week patterns are misdetected.
            // E.g. from the epoch (a Thursday) the next Sunday is still in ISO week 1, so a "YYYY-ww"
            // section formatted with Monday-start weeks would be detected as monthly instead of weekly.
            String r1 = gmtFormat.format(nextRoll(i, epoch, dateFormat.firstDayOfWeek()).toInstant());
            if (!r0.equals(r1)) {
                return i;
            }
        }

        return TOP_OF_TROUBLE; // Deliberately head for trouble...
    }

    /**
     * @return the start of the period of the given type that follows <tt>now</tt>
     */
    static ZonedDateTime nextRoll(int type, ZonedDateTime now, DayOfWeek firstDayOfWeek) {
        LocalDate today = now.toLocalDate();
        ZoneId zone = now.getZone();
        return switch (type) {
            case TOP_OF_MINUTE -> now.truncatedTo(ChronoUnit.MINUTES).plusMinutes(1);
            case TOP_OF_HOUR -> now.truncatedTo(ChronoUnit.HOURS).plusHours(1);
            case HALF_DAY -> now.getHour() < 12 ? today.atTime(12, 0).atZone(zone)
                    : today.plusDays(1).atStartOfDay(zone);
            case TOP_OF_DAY -> today.plusDays(1).atStartOfDay(zone);
            case TOP_OF_WEEK -> today.with(TemporalAdjusters.next(firstDayOfWeek)).atStartOfDay(zone);
            case TOP_OF_MONTH -> today.with(TemporalAdjusters.firstDayOfNextMonth()).atStartOfDay(zone);
            case TOP_OF_YEAR -> today.with(TemporalAdjusters.firstDayOfNextYear()).atStartOfDay(zone);
            default -> throw new IllegalStateException("Unknown periodicity type.");
        };
    }

    private void printPeriodicity(int type) {
        switch (type) {
            case TOP_OF_MINUTE -> logger.debug("DatedSection [{}] to be rolled every minute.", getName());
            case TOP_OF_HOUR -> logger.debug("DatedSection [{}] to be rolled on top of every hour.", getName());
            case HALF_DAY -> logger.debug("DatedSection [{}] to be rolled at midday and midnight.", getName());
            case TOP_OF_DAY -> logger.debug("DatedSection [{}] to be rolled at midnight.", getName());
            case TOP_OF_WEEK -> logger.debug("DatedSection [{}] to be rolled at start of week.", getName());
            case TOP_OF_MONTH -> logger.debug("DatedSection [{}] to be rolled at start of every month.", getName());
            case TOP_OF_YEAR -> logger.debug("DatedSection [{}] to be rolled at start of new year.", getName());
            default -> logger.warn("Unknown periodicity for DatedSection [{}].", getName());
        }
    }

    public void processNewDate(Date d) {
        String dateDirName = _dateFormat.format(Instant.now());
        if (!getBaseDirectory().exists()) {
            logger.debug("Section directory was not found while creatingdated directory: {}, creating it.", dateDirName);
            try {
                getBaseDirectory().getParent().createDirectoryRecursive(getBaseDirectory().getName(), true);
            } catch (FileExistsException e) {
                // this is good, continue
            } catch (FileNotFoundException e) {
                logger.error("Unable to create base directory for section {}", getName(), e);
                return;
            }
        }

        // create the directory
        DirectoryHandle newDir = null;
        try {
            newDir = getBaseDirectory().getDirectoryUnchecked(dateDirName);
        } catch (FileNotFoundException e) {
            // this is good
        } catch (ObjectNotValidException e) {
            logger.error("There is already a non-Directory inode in the place" +
                    "where the new dated directory should go. Remove it first", e);
            return;
        }

        if (newDir == null) { // this is good, this is the standard process
            try {
                DirectoryHandle checkDir = getBaseDirectory().getNonExistentDirectoryHandle(dateDirName);
                if ((checkDir.getParent() != getBaseDirectory()) && (!checkDir.getParent().isRoot())) {
                    try {
                        checkDir.getParent().getParent().createDirectoryRecursive(checkDir.getParent().getName(), true);
                    } catch (FileExistsException e) {
                        // Creating Dir Recursively - Ignore if it already exists
                    }
                }
                newDir = getBaseDirectory().createDirectoryUnchecked(checkDir.getName(), "drftpd", "drftpd");
            } catch (FileExistsException e) {
                logger.error("{} already exists in section {}, this should not happen, we just checked it", dateDirName, getName(), e);
                return;
            } catch (FileNotFoundException e) {
                logger.error("{} base directory does not exist for section {}, this should not happen, we just verified it existed", dateDirName, getName(), e);
                return;
            }
        } else {
            logger.info("DatedDirectory {} already exists in section {}; ensuring the current symlink is correct",
                    dateDirName, getName());
        }
        createLink(newDir);
    }

    private void createLink(DirectoryHandle targetDir) {
        // creating the symlink
        if (_now == null || _now.equals("")) {
            return;
        }
        String linkName = getName() + _now;
        DirectoryHandle root = getGlobalContext().getRoot();
        LinkHandle link = null;
        try {
            link = root.getLinkUnchecked(linkName);
        } catch (FileNotFoundException e) {
            // this is okay, the link was deleted, we will recreate it below
        } catch (ObjectNotValidException e) {
            logger.error("There is already a non-Link inode in the place" +
                    "where the new dated directory should go. Remove it first", e);
            return;
        }
        if (link != null) {
            try {
                link.setTarget(targetDir.getPath());
                link.setLastModified(System.currentTimeMillis());
                return;
                // link's target path has been updated
            } catch (FileNotFoundException e) {
                // will be created below
            }
        }
        try {
            root.createLinkUnchecked(linkName, targetDir.getPath(), "drftpd", "drftpd");
        } catch (FileExistsException e) {
            logger.error("{} already exists in / for section {}, this should not happen, we just deleted it", linkName, getName(), e);
        } catch (FileNotFoundException e) {
            logger.error("Unable to find the Root DirectoryHandle, this should not happen, it's the root!", e);
        }
    }

    @Override
    public void createSectionDir() {
        super.createSectionDir();
        createLink(getCurrentDirectory());
    }

    public void resetDay(Date d) {
        if (_type == TOP_OF_DAY) {
            processNewDate(d);
        }
        resetHour(d);
    }

    public void resetHour(Date d) {
        if (_type == TOP_OF_HOUR) {
            processNewDate(d);
        } else if (_type == HALF_DAY) {
            // midday and midnight, the next two checks of nextRoll for HALF_DAY
            int hour = d.toInstant().atZone(ZoneId.systemDefault()).getHour();
            if (hour == 0 || hour == 12) {
                processNewDate(d);
            }
        }
    }

    public void resetMonth(Date d) {
        if (_type == TOP_OF_MONTH) {
            processNewDate(d);
        }
        // must do this to conform to TimeEventInterface
        resetDay(d);
    }

    public void resetWeek(Date d) {
        if (_type == TOP_OF_WEEK) {
            processNewDate(d);
        }
    }

    public void resetYear(Date d) {
        if (_type == TOP_OF_YEAR) {
            processNewDate(d);
        }
        // must do this to conform to TimeEventInterface
        resetMonth(d);
    }

    /**
     * @return a copy of the format of the dated directory names
     */
    public SimpleDateFormat getDateFormat() {
        return _dateFormat.toSimpleDateFormat();
    }
}
