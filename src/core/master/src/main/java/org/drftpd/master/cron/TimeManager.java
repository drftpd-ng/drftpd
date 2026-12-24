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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.config.ConfigInterface;
import org.drftpd.master.util.CalendarUtils;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.Month;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;

/**
 * @author zubov
 * @version $Id$
 */
public class TimeManager {

    private static final Logger logger = LogManager.getLogger(TimeManager.class);

    private static final long MINUTE = 60 * 1000L;
    private static final long HOUR = MINUTE * 60;

    private final ArrayList<TimeEventInterface> _timedEvents;

    TimerTask _processHour = new TimerTask() {
        public void run() {
            // An exception escaping from here would kill the shared GlobalContext timer for good.
            try {
                processHour(ZonedDateTime.now());
            } catch (Throwable t) {
                logger.error("Error while processing the hourly reset, the timer is kept alive", t);
            }
        }
    };

    /** Start (in ms) of the last hour for which the resets were done. */
    private long _lastHourReset;

    public TimeManager() {
        this(ZonedDateTime.now());
    }

    public TimeManager(ZonedDateTime now) {
        _timedEvents = new ArrayList<>();
        _lastHourReset = CalendarUtils.startOfHour(now).toInstant().toEpochMilli();
        Timer timer = GlobalContext.getGlobalContext().getTimer();
        // setup the next time we need to run an event: the next hour
        Date next = Date.from(CalendarUtils.startOfHour(now.plusHours(1)).toInstant());
        // java.util.Timer only takes a Date
        timer.scheduleAtFixedRate(_processHour, next, HOUR);
        logger.info("TimeManager scheduled the next reset to be at {}", next);
    }

    /**
     * Called by the hourly timer task. The task can run late (host suspend, long GC pause, another task
     * blocking the shared timer), so instead of failing we do the resets for every hour since the last
     * processed one, up to the hour of <code>now</code>. This also skips hours already processed, which
     * happens when the fixed-rate timer fires several times in a row to catch up.
     *
     * @param now the current time
     */
    public synchronized void processHour(ZonedDateTime now) {
        ZonedDateTime current = CalendarUtils.startOfHour(now);
        long currentMillis = current.toInstant().toEpochMilli();
        if (currentMillis <= _lastHourReset) {
            logger.debug("Reset for {} was already processed, skipping", current);
            return;
        }
        long hours = Math.round((currentMillis - _lastHourReset) / (double) HOUR);
        if (hours > 1) {
            // One summary for the whole catch-up instead of one line per missed hour
            logger.warn("Hourly reset is catching up after a pause: processing {} hours, from {} to {}",
                    hours, Instant.ofEpochMilli(_lastHourReset + HOUR).atZone(now.getZone()), current);
        } else if (now.getMinute() != 0) {
            logger.warn("Hourly reset is running late, time is {}, processing the reset for {}", now, current);
        }
        ZonedDateTime hour = Instant.ofEpochMilli(_lastHourReset).atZone(now.getZone());
        while (true) {
            hour = hour.plusHours(1);
            if (hour.isAfter(current)) {
                break;
            }
            _lastHourReset = hour.toInstant().toEpochMilli();
            doReset(hour);
        }
    }

    /**
     * Resets the events for the hour of <code>time</code>, minutes and seconds are ignored.
     */
    public void doReset(ZonedDateTime time) {
        logger.debug("doReset called - {}", time);
        ZonedDateTime hour = CalendarUtils.startOfHour(time);
        DayOfWeek firstDayOfWeek = isEuropeanCalendar() ? DayOfWeek.MONDAY : CalendarUtils.defaultFirstDayOfWeek();
        // TimeEventInterface takes a Date, plugins implement it
        Date date = Date.from(hour.toInstant());

        if (hour.getHour() == 0) {
            // we have started a new day
            if (hour.getDayOfWeek() == firstDayOfWeek) {
                // we have started a new week
                doMethodOnTimeEvents("resetWeek", date);
            }
            if (hour.getDayOfMonth() == 1) {
                // we have started a new month
                if (hour.getMonth() == Month.JANUARY) {
                    doMethodOnTimeEvents("resetYear", date);
                    return;
                }
                doMethodOnTimeEvents("resetMonth", date);
                return;
            }
            doMethodOnTimeEvents("resetDay", date);
            return;
        }
        doMethodOnTimeEvents("resetHour", date);
    }

    private void doMethodOnTimeEvents(String methodName, Date d) {
        List<TimeEventInterface> tempList;
        synchronized (this) {
            tempList = new ArrayList<>(_timedEvents);
        }
        Class<?>[] classArg = new Class<?>[1];
        classArg[0] = Date.class;
        Date[] dateArg = new Date[1];
        dateArg[0] = d;
        for (TimeEventInterface event : tempList) {
            try {
                Method m = TimeEventInterface.class.getDeclaredMethod(methodName,
                        classArg);
                m.invoke(event, d);
            } catch (InvocationTargetException e) {
                logger.error("{} had an error processing {}", event.getClass().getName(), methodName, e.getCause());
            } catch (IllegalAccessException | NoSuchMethodException e) {
                logger.error("{} does not properly implement TimeEventInterface", event.getClass().getName(), e);
            } catch (RuntimeException e) {
                logger.error("{} had an error processing {}", event.getClass().getName(), methodName, e);
            }
        }
    }

    /*
     * Checks conf file to see if european calendar is being used.
     */
    public boolean isEuropeanCalendar() {
        return isEuropeanCalendarEnabled();
    }

    /*
     * Static variant of isEuropeanCalendar() for code that has no TimeManager instance,
     * such as DatedSection.
     */
    public static boolean isEuropeanCalendarEnabled() {
        ConfigInterface config = GlobalContext.getConfig();
        // Complain about this situation as it should not happen!
        if (config == null) {
            logger.error("Config from GlobalContext is null, this should not be possible!");
            return false;
        }
        return config.getMainProperties().getProperty("european.cal", "false").equalsIgnoreCase("true");
    }

    public void processTimeEventsSinceDate(Instant since) {
        processTimeEventsBetweenDates(since, Instant.now());
    }

    /**
     * Should be called on startup after the appropriate TimeEventInterfaces have been added
     *
     * @param from The start date
     * @param to   The end date
     */
    public void processTimeEventsBetweenDates(Instant from, Instant to) {
        ZonedDateTime time = from.atZone(ZoneId.systemDefault());
        while (!time.toInstant().isAfter(to)) {
            doReset(time);
            time = time.plusHours(1);
        }
    }

    public synchronized void addTimeEvent(TimeEventInterface event) {
        _timedEvents.add(event);
    }

    public synchronized void removeTimeEvent(TimeEventInterface event) {
        _timedEvents.remove(event);
    }
}
