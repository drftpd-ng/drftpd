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

import org.drftpd.master.util.LogMasker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

public class SiteBotLogMaskTest {

    private static final String M = LogMasker.MASK;

    @Test
    public void testRawPrivmsgMasked() {
        assertEquals(":nick!id@host PRIVMSG bot :!invite bob " + M,
                SiteBot.maskCommandForLog(":nick!id@host PRIVMSG bot :!invite bob secret", "!"));
        assertEquals(":nick!id@host PRIVMSG bot :!ident bob " + M,
                SiteBot.maskCommandForLog(":nick!id@host PRIVMSG bot :!ident bob secret", "!"));
        assertEquals(":nick!id@host PRIVMSG bot :!chpass bob " + M,
                SiteBot.maskCommandForLog(":nick!id@host PRIVMSG bot :!chpass bob secret", "!"));
        assertEquals("@time=x :nick!id@host PRIVMSG #chan :!adduser bob " + M + " *@1.2.3.4",
                SiteBot.maskCommandForLog("@time=x :nick!id@host PRIVMSG #chan :!adduser bob secret *@1.2.3.4", "!"));
        assertEquals(":nick!id@host PRIVMSG bot :.setblowfish " + M,
                SiteBot.maskCommandForLog(":nick!id@host PRIVMSG bot :.setblowfish mykey", "."));
    }

    @Test
    public void testDecryptedMessageMasked() {
        assertEquals("!passwd " + M, SiteBot.maskCommandForLog("!passwd secret", "!"));
        assertEquals("!gadduser grp bob " + M, SiteBot.maskCommandForLog("!gadduser grp bob secret", "!"));
    }

    @Test
    public void testOtherLinesUnchanged() {
        String[] lines = {
                ":nick!id@host PRIVMSG #chan :!who",
                ":nick!id@host PRIVMSG #chan :invite bob secret",
                ":nick!id@host PRIVMSG #chan :+OK abcdef",
                ":server 001 bot :Welcome",
                "PING :server",
                "!new",
                "hello there",
        };
        for (String line : lines) {
            assertEquals(line, SiteBot.maskCommandForLog(line, "!"));
        }
        assertEquals("!invite bob secret", SiteBot.maskCommandForLog("!invite bob secret", null));
        assertNull(SiteBot.maskCommandForLog(null, "!"));
    }
}
