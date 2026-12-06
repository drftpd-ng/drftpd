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

public class OutputThreadLogMaskTest {

    private static final String M = LogMasker.MASK;

    @Test
    public void testServerPassAndOper() {
        assertEquals("PASS <masked>", OutputThread.maskForLog("PASS serverpw"));
        assertEquals("OPER admin " + M, OutputThread.maskForLog("OPER admin operpw"));
    }

    @Test
    public void testJoinKeys() {
        assertEquals("JOIN #chan " + M, OutputThread.maskForLog("JOIN #chan chankey"));
        assertEquals("JOIN #a,#b " + M, OutputThread.maskForLog("JOIN #a,#b key1,key2"));
        assertEquals("JOIN #chan", OutputThread.maskForLog("JOIN #chan"));
    }

    @Test
    public void testNickServ() {
        assertEquals("PRIVMSG nickserv :identify " + M, OutputThread.maskForLog("PRIVMSG nickserv :identify nspw"));
        assertEquals("PRIVMSG nickserv :register " + M,
                OutputThread.maskForLog("PRIVMSG nickserv :register nspw me@example.org"));
        assertEquals("PRIVMSG nickserv :group " + M, OutputThread.maskForLog("PRIVMSG nickserv :group mainnick nspw"));
        assertEquals("PRIVMSG NickServ@services.example :IDENTIFY " + M,
                OutputThread.maskForLog("PRIVMSG NickServ@services.example :IDENTIFY bot nspw"));
        assertEquals("PRIVMSG Q@CServe.quakenet.org :AUTH " + M,
                OutputThread.maskForLog("PRIVMSG Q@CServe.quakenet.org :AUTH bot qpw"));
        assertEquals("NICKSERV IDENTIFY " + M, OutputThread.maskForLog("NICKSERV IDENTIFY nspw"));
        assertEquals("NS identify " + M, OutputThread.maskForLog("NS identify nspw"));
        // other services messages are kept
        assertEquals("PRIVMSG chanserv :invite #chan", OutputThread.maskForLog("PRIVMSG chanserv :invite #chan"));
        assertEquals("PRIVMSG nickserv :info bot", OutputThread.maskForLog("PRIVMSG nickserv :info bot"));
    }

    @Test
    public void testBlowfishKeyListing() {
        assertEquals("PRIVMSG bob :#chan - cbc - " + M,
                OutputThread.maskForLog("PRIVMSG bob :#chan - cbc - cbc:secretkey"));
        assertEquals("PRIVMSG bob :#chan - ecb - " + M, OutputThread.maskForLog("PRIVMSG bob :#chan - ecb - secret key"));
        assertEquals("NOTICE bob :#chan - CBC - " + M, OutputThread.maskForLog("NOTICE bob :#chan - CBC - cbc:k"));
    }

    @Test
    public void testOtherLinesUnchanged() {
        String[] lines = {
                "PRIVMSG #chan :[NEW] some.release by bob",
                "PRIVMSG bob :+OK abcdefgh",
                "NOTICE bob :DH1080_INIT abc CBC",
                "PRIVMSG bob :a - b - c",
                "NICK bot",
                "USER bot 8 * :DrFTPD bot",
                "MODE bot +i",
                "PONG :server",
                "PART #chan",
        };
        for (String line : lines) {
            assertEquals(line, OutputThread.maskForLog(line));
        }
        assertNull(OutputThread.maskForLog(null));
    }
}
