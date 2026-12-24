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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.cron.TimeManager;
import org.drftpd.master.permissions.Permission;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.util.UserComparator;
import org.drftpd.master.util.CalendarUtils;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.*;

/**
 * @author CyBeR
 * @version $Id: TrialType.java 1925 2009-06-15 21:46:05Z CyBeR $
 */

public abstract class TrialType {
    protected static final Logger logger = LogManager.getLogger(TrialType.class);

    private final String _eventtype;
    private final String _name;
    private final String _pass;
    private final String _fail;
    private final int _period; // 3 = daily | 2 = weekly | 1 = monthly
    private String _periodstr;
    private final Permission _perms;
    private boolean _euroTime;

    /*
     * Loads all the .conf information for the specific type
     */
    public TrialType(Properties p, int confnum, String type) {
        _eventtype = type;
        _name = p.getProperty(confnum + ".name", "").trim();
        _pass = p.getProperty(confnum + ".pass", "").trim();
        _fail = p.getProperty(confnum + ".fail", "").trim();
        _perms = new Permission(p.getProperty(confnum + ".perms", "").trim());

        if (_name.isEmpty()) {
            throw new RuntimeException("Invalid Name for " + confnum + ".name - Skipping Config");
        }

        // Check to make sure the period is valid
        try {
            _period = Integer.parseInt(p.getProperty(confnum + ".period", "0").trim());
            if ((_period < 1) || (_period > 3)) {
                throw new NumberFormatException("Period Out Of Range");
            }
        } catch (NumberFormatException e) {
            throw new RuntimeException("Invalid Period for " + confnum + ".period - Skipping Config");
        }
        switch (_period) {
            case 1 -> _periodstr = "MONTHUP";
            case 2 -> _periodstr = "WKUP";
            case 3 -> _periodstr = "DAYUP";
        }

        _euroTime = false;
        TimeManager timemgr = new TimeManager();
        if (timemgr.isEuropeanCalendar()) {
            _euroTime = true;
        }

    }

    protected String getName() {
        return _name;
    }

    protected String getEventType() {
        return _eventtype;
    }

    protected Permission getPerms() {
        return _perms;
    }

    protected int getPeriod() {
        return _period;
    }

    protected String getPeriodStr() {
        return _periodstr;
    }

    protected String getPass() {
        return _pass;
    }

    protected String getFail() {
        return _fail;
    }

    protected ArrayList<User> getUsers() {
        Collection<User> users = GlobalContext.getGlobalContext().getUserManager().getAllUsers();
        ArrayList<User> filteredusers = new ArrayList<>();
        for (User user : users) {
            if ((getPerms().check(user)) && (!user.isDeleted())) {
                filteredusers.add(user);
            }
        }
        filteredusers.sort(new UserComparator(getPeriodStr()));
        return filteredusers;
    }

    protected String getRemainingTime() {
        DayOfWeek firstDayOfWeek = _euroTime ? DayOfWeek.MONDAY : CalendarUtils.defaultFirstDayOfWeek();
        return remainingTime(ZonedDateTime.now(), firstDayOfWeek, _period);
    }

    static String remainingTime(ZonedDateTime now, DayOfWeek firstDayOfWeek, int period) {
        // The period ends at the start (with the same milliseconds) of the next day, week or month: 3 = daily,
        // 2 = weekly, 1 = monthly
        LocalDate today = now.toLocalDate();
        LocalDate first = switch (period) {
            case 1 -> today.withDayOfMonth(1);
            case 2 -> today.with(TemporalAdjusters.previousOrSame(firstDayOfWeek));
            default -> today;
        };
        // A midnight that exists twice is the later one, one that DST skips moves forward
        ZonedDateTime end = first.atTime(LocalTime.ofNanoOfDay(now.getNano())).atZone(now.getZone())
                .withLaterOffsetAtOverlap();
        end = switch (period) {
            case 1 -> end.plusMonths(1).withLaterOffsetAtOverlap();
            case 2 -> end.plusWeeks(1);
            case 3 -> end.plusDays(1);
            default -> end;
        };

        long diff = end.toInstant().toEpochMilli() - now.toInstant().toEpochMilli();
        long diffSeconds = diff / 1000;
        long diffMinutes = diff / (60 * 1000);
        long diffHours = diff / (60 * 60 * 1000);
        long diffDays = diff / (24 * 60 * 60 * 1000);

        if (diffDays > 0) {
            return diffDays + " Days";
        }
        if (diffHours > 0) {
            return diffHours + " Hours";
        }
        if (diffMinutes > 0) {
            return diffMinutes + " Minutes";
        }
        return diffSeconds + " Seconds";
    }

    public abstract void doTrial();

    public abstract void doTop(CommandRequest request, ResourceBundle bundle, CommandResponse response);

    public abstract void doCut(CommandRequest request, ResourceBundle bundle, CommandResponse response);

    public abstract void doPassed(CommandRequest request, ResourceBundle bundle, CommandResponse response);
}