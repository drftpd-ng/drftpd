/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 3
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.master.sitebot;

import org.drftpd.common.misc.CaseInsensitiveHashMap;
import org.drftpd.master.sitebot.config.SiteBotConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Socket;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Which channels the bot joins with blowfish on: none without a key or with an unknown mode, and
 * such a channel doesn't keep the bot out of the other ones.
 */
public class SiteBotChannelBlowfishTest {

    private final StringWriter _sent = new StringWriter();
    private SiteBot _bot;

    @BeforeEach
    public void setUp() throws Exception {
        SiteBotTestSupport.installUserManager();
        _bot = SiteBotTestSupport.newBot();
        field("_nick").set(_bot, "drftpd");
        field("_inputThread").set(_bot, new InputThread(_bot, new Socket(),
                new BufferedReader(new StringReader("")), new BufferedWriter(_sent)));
    }

    private static Field field(String name) throws Exception {
        Field f = SiteBot.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    /** Sets the config to the channels #c1, #c2 ... with a key and a mode each (null: line missing) */
    private void config(boolean blowfish, String... keyModes) throws Exception {
        Properties p = SiteBotSaslConnectTest.baseProperties(6667, false);
        p.setProperty("channel.autojoin", "true");
        p.setProperty("blowfish.enable", String.valueOf(blowfish));
        for (int i = 0; i < keyModes.length; i += 2) {
            String chan = "channel." + (i / 2 + 1);
            p.setProperty(chan, "#C" + (i / 2 + 1));
            p.setProperty(chan + ".perms", "*");
            if (keyModes[i] != null) {
                p.setProperty(chan + ".blowkey", keyModes[i]);
            }
            if (keyModes[i + 1] != null) {
                p.setProperty(chan + ".blowmode", keyModes[i + 1]);
            }
        }
        field("_config").set(_bot, new SiteBotConfig(p));
    }

    /** What connecting and SITE RELOAD call. @return the lines sent to the server */
    private List<String> joinChannels() throws Exception {
        Method m = SiteBot.class.getDeclaredMethod("joinChannels");
        m.setAccessible(true);
        m.invoke(_bot);
        return sent();
    }

    private List<String> sent() {
        List<String> lines = _sent.toString().lines().toList();
        _sent.getBuffer().setLength(0);
        return lines;
    }

    @SuppressWarnings("unchecked")
    private CaseInsensitiveHashMap<String, BlowfishManager> ciphers() throws Exception {
        return (CaseInsensitiveHashMap<String, BlowfishManager>) field("_ciphers").get(_bot);
    }

    @SuppressWarnings("unchecked")
    private void botIsIn(String channel) throws Exception {
        ((CaseInsensitiveHashMap<String, HashMap<IrcUser, IrcUser>>) field("_channels").get(_bot))
                .put(channel, new HashMap<>());
    }

    @Test
    public void knownModesAreJoined() throws Exception {
        config(true, "k1", "cbc", "k2", "ecb", "k3", null, "k4", "CBC", "k5", "Ecb", "k6", "ecb ", "cbc:k7", "aead");
        assertEquals(List.of("JOIN #C1", "JOIN #C2", "JOIN #C3", "JOIN #C4", "JOIN #C5", "JOIN #C6", "JOIN #C7"),
                joinChannels());
        for (int i : new int[]{1, 3, 4, 7}) {
            assertTrue(ciphers().get("#c" + i).isCBC(), "#c" + i);
        }
        for (int i : new int[]{2, 5, 6}) {
            assertFalse(ciphers().get("#c" + i).isCBC(), "#c" + i);
        }
    }

    @Test
    public void unknownModeIsNotEcb() throws Exception {
        config(true, "k1", "cbcc", "k2", "aead", "k3", "", "k4", "cbc");
        assertEquals(List.of("JOIN #C4"), joinChannels());
        assertEquals(Set.of("#c4"), ciphers().keySet());
        assertEquals(Set.of("#c4"), _bot.getWriters().keySet());
    }

    @Test
    public void channelWithoutKeyDoesNotStopTheOthers() throws Exception {
        config(true, "k1", "cbc", null, "cbc", "", "cbc", "k4", "cbc");
        assertEquals(List.of("JOIN #C1", "JOIN #C4"), joinChannels());
        assertEquals(Set.of("#c1", "#c4"), _bot.getWriters().keySet());
    }

    @Test
    public void settingsDontMatterWithoutBlowfish() throws Exception {
        config(false, null, null, "k2", "nonsense");
        assertEquals(List.of("JOIN #C1", "JOIN #C2"), joinChannels());
        assertTrue(ciphers().isEmpty());
    }

    @Test
    public void reloadLeavesRefusedChannel() throws Exception {
        config(true, "k1", "cbc", "k2", "cbc");
        joinChannels();
        botIsIn("#C1");
        botIsIn("#C2");
        // same settings: nothing is sent
        assertEquals(List.of(), joinChannels());

        config(true, "k1", "cbcc", "k2", "cbc");
        assertEquals(List.of("PART #C1 :No longer servicing this channel"), joinChannels());
        assertEquals(Set.of("#c2"), ciphers().keySet());
        assertEquals(Set.of("#c2"), _bot.getWriters().keySet());
    }

    @Test
    public void inviteToRefusedChannelIsIgnored() throws Exception {
        config(true, "k1", "cbcc", null, null, "k3", "ecb");
        for (int i = 1; i <= 3; i++) {
            _bot.handleLine(":ChanServ!services@services.example.org INVITE drftpd :#c" + i);
        }
        assertEquals(List.of("JOIN #C3"), sent());
        assertEquals(Set.of("#c3"), _bot.getWriters().keySet());
    }

    @Test
    public void managerRefusesUnknownMode() {
        assertThrows(IllegalArgumentException.class, () -> new BlowfishManager("key", "cbcc"));
        assertThrows(IllegalArgumentException.class, () -> new BlowfishManager("key", null));
    }
}
