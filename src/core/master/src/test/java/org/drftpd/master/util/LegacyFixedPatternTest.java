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

import org.junit.jupiter.api.Test;

import java.text.SimpleDateFormat;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The fixed patterns that moved from SimpleDateFormat to LegacyDateTimeFormatter (GINFO created, AFS
 * announce, dupe copy creation time, index suffix) must print the same text in every locale.
 */
public class LegacyFixedPatternTest {

    @Test
    public void sameTextAsSimpleDateFormatInEveryLocale() {
        List<String> differences = new ArrayList<>();
        String[] zones = {"UTC", "Europe/Paris", "America/Havana", "Asia/Kolkata"};
        String[] instants = {"2024-02-29T00:00:00Z", "2026-03-29T01:00:00Z", "2026-10-25T00:30:00Z",
                "2026-12-31T23:59:59.999Z", "2027-05-09T12:05:07Z"};
        for (String pattern : new String[]{"d MMM yyyy HH:mm:ss", "MM/dd/yy h:mma", "yyyy.MM.dd HH:mm:ss",
                "yyyyMMdd-HHmmss"}) {
            for (Locale locale : Locale.getAvailableLocales()) {
                for (String zone : zones) {
                    SimpleDateFormat legacy = new SimpleDateFormat(pattern, locale);
                    legacy.setTimeZone(TimeZone.getTimeZone(zone));
                    var formatter = LegacyDateTimeFormatter.ofPattern(pattern, locale,
                            TimeZone.getTimeZone(zone).toZoneId());
                    for (String instant : instants) {
                        Instant i = Instant.parse(instant);
                        String expected = legacy.format(Date.from(i));
                        String actual = formatter.format(i);
                        if (!expected.equals(actual) && differences.size() < 20) {
                            differences.add(pattern + " " + locale + " " + zone + ": " + expected + " / " + actual);
                        }
                    }
                }
            }
        }
        assertEquals(List.of(), differences);
    }
}
