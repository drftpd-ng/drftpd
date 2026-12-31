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
import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.tests.EmptyMainConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.ZonedDateTime;
import java.time.ZoneId;
import java.util.Calendar;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A sections reload must not leave the time events of the previous sections registered (each reload used
 * to add one more registration, so the events fired once more per reload).
 */
@ExtendWith(EmptyMainConfig.class)
public class SectionTimeEventsTest {

    private static DatedSectionRolloverTest.RecordingSection daily() {
        return new DatedSectionRolloverTest.RecordingSection("yyyyMMdd");
    }

    private static void midnight(TimeManager tm) {
        Calendar cal = Calendar.getInstance();
        cal.clear();
        cal.set(2026, Calendar.DECEMBER, 4, 0, 0, 0);
        tm.doReset(cal.toInstant().atZone(ZoneId.systemDefault()));
    }

    @Test
    public void reloadReplacesThePreviousRegistrations() {
        TimeManager tm = new TimeManager(ZonedDateTime.now());
        SectionTimeEvents events = new SectionTimeEvents(tm::addTimeEvent, tm::removeTimeEvent);

        DatedSectionRolloverTest.RecordingSection first = daily();
        events.replace(List.of(first));
        midnight(tm);
        assertEquals(1, first.rolls.size());

        // reloads: new section objects for the same section
        DatedSectionRolloverTest.RecordingSection second = daily();
        events.replace(List.of(second));
        DatedSectionRolloverTest.RecordingSection third = daily();
        events.replace(List.of(third));
        midnight(tm);
        assertEquals(1, first.rolls.size(), "the replaced section must not roll anymore");
        assertEquals(0, second.rolls.size());
        assertEquals(1, third.rolls.size(), "exactly once, not once per reload");
    }

    @Test
    public void sameSectionReplacedByItselfRollsOnce() {
        TimeManager tm = new TimeManager(ZonedDateTime.now());
        SectionTimeEvents events = new SectionTimeEvents(tm::addTimeEvent, tm::removeTimeEvent);
        DatedSectionRolloverTest.RecordingSection section = daily();
        events.replace(List.of(section));
        events.replace(List.of(section));
        midnight(tm);
        assertEquals(1, section.rolls.size());
    }

    @Test
    public void removedSectionsStopRolling() {
        TimeManager tm = new TimeManager(ZonedDateTime.now());
        SectionTimeEvents events = new SectionTimeEvents(tm::addTimeEvent, tm::removeTimeEvent);
        DatedSectionRolloverTest.RecordingSection section = daily();
        events.replace(List.of(section));
        events.replace(List.<SectionInterface>of());
        midnight(tm);
        assertEquals(0, section.rolls.size());
    }

    @Test
    public void plainSectionsAreNotRegistered() {
        SectionTimeEvents events = new SectionTimeEvents(e -> {
            throw new AssertionError("not a time event");
        }, e -> {
        });
        events.replace(List.of(new PlainSection("X", new DirectoryHandle("/X"))));
    }
}
