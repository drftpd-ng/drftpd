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
package org.drftpd.master.sitebot;

import org.drftpd.common.misc.CaseInsensitiveHashMap;
import org.drftpd.master.sitebot.config.SiteBotConfig;
import org.junit.jupiter.api.Test;

import java.io.BufferedWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Text from IRC users must not be able to add lines to what the bot sends to the server.
 */
public class SiteBotLineBreakTest {

    private static Object getField(SiteBot bot, String name) throws Exception {
        Field f = SiteBot.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(bot);
    }

    private static void setField(SiteBot bot, String name, Object value) throws Exception {
        Field f = SiteBot.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(bot, value);
    }

    @Test
    public void rawLineStaysOneLine() throws Exception {
        SiteBot bot = SiteBotTestSupport.newBot();
        StringWriter out = new StringWriter();
        BufferedWriter writer = new BufferedWriter(out);
        OutputThread.sendRawLine(bot, writer, "PRIVMSG #chan :hello\r\nQUIT :bye\0\n");
        assertEquals("PRIVMSG #chan :hello  QUIT :bye \r\n", out.toString());
    }

    @SuppressWarnings("unchecked")
    @Test
    public void decryptedChannelTextHasNoLineBreaks() throws Exception {
        SiteBot bot = SiteBotTestSupport.newBot();
        Properties p = SiteBotSaslConnectTest.baseProperties(6667, false);
        p.setProperty("blowfish.enable", "true");
        p.setProperty("command.trigger", "!");
        setField(bot, "_config", new SiteBotConfig(p));
        BlowfishManager cipher = new BlowfishManager("channelkey", BlowfishManager.CBC);
        ((CaseInsensitiveHashMap<String, BlowfishManager>) getField(bot, "_ciphers")).put("#chan", cipher);
        List<String> heard = new ArrayList<>();
        setField(bot, "_listeners", List.<ListenerInterface>of(
                (botName, channel, sender, hostname, message) -> heard.add(message)));

        bot.onMessage("#chan", "Mallory", "mallory", "mallory.example.net",
                cipher.encrypt("hello\r\nPRIVMSG #chan :bye\n"));
        assertEquals(List.of("helloPRIVMSG #chan :bye"), heard);
    }

    @Test
    public void removeLineBreaks() {
        assertEquals("ab", SiteBot.removeLineBreaks("\0a\r\nb\n"));
        assertNull(SiteBot.removeLineBreaks(null));
    }
}
