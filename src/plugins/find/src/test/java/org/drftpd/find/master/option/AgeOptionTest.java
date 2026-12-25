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
package org.drftpd.find.master.option;

import org.drftpd.master.commands.ImproperUsageException;
import org.drftpd.master.indexation.AdvancedSearchParams;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Pins which dates SITE FIND -age accepts and what they mean. */
public class AgeOptionTest {

    private static String age(String range) {
        AdvancedSearchParams params = new AdvancedSearchParams();
        try {
            new AgeOption().executeOption("age", new String[]{range}, params, null);
        } catch (ImproperUsageException e) {
            return e.getMessage();
        }
        return instant(params.getMinAge()) + " " + instant(params.getMaxAge());
    }

    private static String instant(Long millis) {
        return millis == null ? "null" : Instant.ofEpochMilli(millis).toString();
    }

    @Test
    public void dateRanges() {
        TimeZone saved = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Paris"));
            List<String> out = new ArrayList<>();
            for (String range : new String[]{"2026.01.31", "2026.01.31:2026.12.31", ":2026.03.29", "2026.10.25:",
                    "2026.03.29.02.30.00:", "2026.10.25.02.30.00:",
                    // lenient: out of range fields roll over, other lengths are refused
                    "2026.13.45:", "2026.02.30:", "2026.1.5.zz.:", "26.01.31:", "2026-01-31:", "abcdefghij:",
                    ":abcdefghij"}) {
                out.add(range + " = " + age(range));
            }
            assertEquals("""
                2026.01.31 = 2026-01-30T23:00:00Z 2026-01-30T23:00:00Z
                2026.01.31:2026.12.31 = 2026-01-30T23:00:00Z 2026-12-30T23:00:00Z
                :2026.03.29 = null 2026-03-28T23:00:00Z
                2026.10.25: = 2026-10-24T22:00:00Z null
                2026.03.29.02.30.00: = 2026-03-29T01:30:00Z null
                2026.10.25.02.30.00: = 2026-10-25T01:30:00Z null
                2026.13.45: = 2027-02-13T23:00:00Z null
                2026.02.30: = 2026-03-01T23:00:00Z null
                2026.1.5.zz.: = Invalid date format for min age.
                26.01.31: = Invalid date format for min age.
                2026-01-31: = Invalid start date format
                abcdefghij: = Invalid start date format
                :abcdefghij = Invalid end date format""", String.join("\n", out));
        } finally {
            TimeZone.setDefault(saved);
        }
    }
}
