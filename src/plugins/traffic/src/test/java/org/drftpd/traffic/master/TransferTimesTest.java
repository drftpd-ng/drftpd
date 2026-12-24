package org.drftpd.traffic.master;

import org.drftpd.traffic.master.types.ban.TrafficBan;
import org.drftpd.traffic.master.types.def.TrafficDefault;
import org.drftpd.traffic.master.types.kick.TrafficKick;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        assertEquals(0, type.getStallTime());
        assertEquals(0, type.getGrace());
        assertEquals(20_000, type.getMinSpeed());
    }

    @Test
    void validValuesAreMilliseconds() {
        TrafficType type = new TrafficKick(rule("1.stalltime", " 30 ", "1.grace", "1"), 1, "kick");
        assertEquals(30_000, type.getStallTime());
        assertEquals(1_000, type.getGrace());
    }

    @Test
    void invalidValuesAreIgnoredAndKeepTheRestOfTheType() {
        for (String bad : new String[]{"-1", "4", "3601", "30s", "abc", "99999999999"}) {
            TrafficType type = new TrafficKick(rule("1.stalltime", bad), 1, "kick");
            assertEquals(0, type.getStallTime(), bad);
            assertEquals(20_000, type.getMinSpeed());
        }
        assertEquals(0, new TrafficKick(rule("1.grace", "-3"), 1, "kick").getGrace());
        assertEquals(0, new TrafficKick(rule("1.stalltime", "0", "1.grace", "0"), 1, "kick").getStallTime());
    }

    @Test
    void onlyKickAndBanEndATransferThemselves() {
        assertTrue(new TrafficKick(rule(), 1, "kick").stopsTransfer());
        assertTrue(new TrafficBan(rule(), 1, "ban").stopsTransfer());
        assertFalse(new TrafficDefault(rule(), 1, "default").stopsTransfer());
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
