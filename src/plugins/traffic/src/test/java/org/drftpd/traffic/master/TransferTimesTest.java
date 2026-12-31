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
package org.drftpd.traffic.master;

import org.drftpd.traffic.master.types.ban.TrafficBan;
import org.drftpd.traffic.master.types.def.TrafficDefault;
import org.drftpd.traffic.master.types.kick.TrafficKick;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class TransferTimesTest {

    private static Properties rule(String... keysAndValues) {
        Properties p = new Properties();
        p.setProperty("1.name", "Slow");
        p.setProperty("1.minspeed", "20");
        p.setProperty("1.include", "/MP3/.*");
        p.setProperty("1.perms", "*");
        p.setProperty("1.up", "true");
        for (int i = 0; i < keysAndValues.length; i += 2) {
            p.setProperty(keysAndValues[i], keysAndValues[i + 1]);
        }
        return p;
    }

    @Test
    void anOldConfigHasNoStallAndNoGrace() {
        TrafficType type = new TrafficKick(rule(), 1, "kick");
        assertEquals(0, type.getStallTime(true));
        assertEquals(0, type.getStallTime(false));
        assertEquals(0, type.getGrace());
        assertEquals(20_000, type.getMinSpeed());
    }

    @Test
    void validValuesAreMilliseconds() {
        TrafficType type = new TrafficKick(rule("1.stalltime", " 30 ", "1.grace", "1"), 1, "kick");
        assertEquals(30_000, type.getStallTime(true));
        assertEquals(1_000, type.getGrace());
    }

    @Test
    void aStallTimeWhichAHealthyTransferCouldMeetIsRaised() {
        TrafficType type = new TrafficKick(rule("1.stalltime", "5", "1.dn", "true"), 1, "kick");
        assertEquals(30_000, type.getStallTime(true));
        assertEquals(60_000, type.getStallTime(false));
        type = new TrafficKick(rule("1.stalltime", "600"), 1, "kick");
        assertEquals(600_000, type.getStallTime(true));
        assertEquals(600_000, type.getStallTime(false));
    }

    @Test
    void invalidValuesAreIgnoredAndKeepTheRestOfTheType() {
        for (String bad : new String[]{"-1", "4", "3601", "30s", "abc", "99999999999"}) {
            TrafficType type = new TrafficKick(rule("1.stalltime", bad), 1, "kick");
            assertEquals(0, type.getStallTime(true), bad);
            assertEquals(20_000, type.getMinSpeed());
        }
        assertEquals(0, new TrafficKick(rule("1.grace", "-3"), 1, "kick").getGrace());
        assertEquals(0, new TrafficKick(rule("1.stalltime", "0", "1.grace", "0"), 1, "kick").getStallTime(true));
    }

    @Test
    void theFirstMatchingTypeWins() {
        // "%" is the only entry matching the null user of this test
        TrafficType first = new TrafficKick(rule("1.exclude", "/MP3/PRE/.*", "1.perms", "%"), 1, "kick");
        TrafficType second = new TrafficDefault(rule("1.include", "*", "1.dn", "true", "1.perms", "%"), 1, "default");
        List<TrafficType> types = List.of(first, second);
        assertSame(first, TrafficManager.findType(types, null, "/MP3/Release", true));
        assertSame(second, TrafficManager.findType(types, null, "/MP3/PRE/Release", true));
        assertSame(second, TrafficManager.findType(types, null, "/MP3/Release", false));
        assertNull(TrafficManager.findType(List.of(first), null, "/MP3/Release", false));
    }
}
