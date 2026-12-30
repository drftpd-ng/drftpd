/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */
package org.drftpd.trial.master;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class TrialManagerResetTest {

    @Test
    public void newYearEndsAMonthAndADayToo() {
        // TimeManager calls resetYear() instead of resetMonth() and resetDay() on January 1st
        List<Date> months = new ArrayList<>();
        List<Date> days = new ArrayList<>();
        TrialManagerReset reset = new TrialManagerReset() {
            @Override
            public void resetMonth(Date d) {
                months.add(d);
                super.resetMonth(d);
            }

            @Override
            public void resetDay(Date d) {
                days.add(d);
            }
        };
        Date newYear = new Date();

        reset.resetYear(newYear);

        assertEquals(List.of(newYear), months);
        assertEquals(List.of(newYear), days);
    }
}
