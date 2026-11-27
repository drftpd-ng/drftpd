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

import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

public class LogMaskerTest {

    private static final String M = LogMasker.MASK;

    @Test
    public void testPass() {
        assertEquals(M, LogMasker.maskArgument("PASS", "secret"));
        assertEquals(M, LogMasker.maskArgument("PASS", "secret with spaces"));
        assertEquals("PASS " + M, LogMasker.maskCommandLine("PASS secret"));
        assertEquals("pass " + M, LogMasker.maskCommandLine("pass secret"));
        assertEquals("PASS", LogMasker.maskCommandLine("PASS"));
        assertNull(LogMasker.maskArgument("PASS", null));
    }

    @Test
    public void testPasswd() {
        assertEquals(M, LogMasker.maskArgument("SITE PASSWD", "newsecret"));
        assertEquals("SITE PASSWD " + M, LogMasker.maskCommandLine("SITE PASSWD newsecret"));
        assertEquals("site passwd " + M, LogMasker.maskCommandLine("site passwd newsecret"));
        assertEquals(M, LogMasker.maskArgument("passwd", "newsecret"));
        assertEquals("passwd " + M, LogMasker.maskCommandLine("passwd newsecret"));
        assertEquals("SITE PASSWD", LogMasker.maskCommandLine("SITE PASSWD"));
        assertNull(LogMasker.maskArgument("SITE PASSWD", null));
    }

    @Test
    public void testChpass() {
        assertEquals("bob " + M, LogMasker.maskArgument("SITE CHPASS", "bob secret"));
        assertEquals("bob " + M, LogMasker.maskArgument("chpass", "bob secret"));
        assertEquals("SITE CHPASS bob " + M, LogMasker.maskCommandLine("SITE CHPASS bob secret"));
        assertEquals("chpass bob " + M, LogMasker.maskCommandLine("chpass bob secret"));
        // only the user name: nothing to mask
        assertEquals("bob", LogMasker.maskArgument("SITE CHPASS", "bob"));
        assertEquals("SITE CHPASS", LogMasker.maskCommandLine("SITE CHPASS"));
    }

    @Test
    public void testAddUser() {
        assertEquals("bob " + M + " *@127.0.0.1 *@10.0.0.1",
                LogMasker.maskArgument("SITE ADDUSER", "bob secret *@127.0.0.1 *@10.0.0.1"));
        assertEquals("bob " + M, LogMasker.maskArgument("adduser", "bob secret"));
        assertEquals("SITE ADDUSER bob " + M + " *@127.0.0.1",
                LogMasker.maskCommandLine("SITE ADDUSER bob secret *@127.0.0.1"));
        assertEquals("bob", LogMasker.maskArgument("SITE ADDUSER", "bob"));
        assertEquals("SITE ADDUSER", LogMasker.maskCommandLine("SITE ADDUSER"));
    }

    @Test
    public void testGAddUser() {
        assertEquals("grp bob " + M + " *@127.0.0.1",
                LogMasker.maskArgument("SITE GADDUSER", "grp bob secret *@127.0.0.1"));
        assertEquals("grp bob " + M, LogMasker.maskArgument("gadduser", "grp bob secret"));
        assertEquals("SITE GADDUSER grp bob " + M, LogMasker.maskCommandLine("SITE GADDUSER grp bob secret"));
        assertEquals("grp bob", LogMasker.maskArgument("SITE GADDUSER", "grp bob"));
        assertEquals("SITE GADDUSER", LogMasker.maskCommandLine("SITE GADDUSER"));
    }

    @Test
    public void testSiteBotUserCommands() {
        for (String cmd : new String[]{"SITE IDENT", "ident", "invite", "SITE UNIDENT", "unident"}) {
            assertEquals("bob " + M, LogMasker.maskArgument(cmd, "bob secret"), cmd);
            assertEquals(cmd + " bob " + M, LogMasker.maskCommandLine(cmd + " bob secret"), cmd);
            assertEquals("bob", LogMasker.maskArgument(cmd, "bob"), cmd);
            assertEquals(cmd, LogMasker.maskCommandLine(cmd), cmd);
        }
        // SITE INVITE over FTP takes [<botname>] <nick>, no secret
        assertEquals("mybot bobnick", LogMasker.maskArgument("SITE INVITE", "mybot bobnick"));
        assertEquals("SITE INVITE bobnick", LogMasker.maskCommandLine("SITE INVITE bobnick"));
    }

    @Test
    public void testBlowfishKeys() {
        for (String cmd : new String[]{"SITE SETBLOWFISH", "setblowfish", "SITE SETKEY", "setkey"}) {
            assertEquals(M, LogMasker.maskArgument(cmd, "mykey"), cmd);
            assertEquals(M, LogMasker.maskArgument(cmd, "mybot mykey"), cmd);
            assertEquals(cmd + " " + M, LogMasker.maskCommandLine(cmd + " mybot mykey"), cmd);
            assertEquals(cmd, LogMasker.maskCommandLine(cmd), cmd);
        }
    }

    @Test
    public void testWhitespace() {
        assertEquals("SITE  CHPASS  bob  " + M, LogMasker.maskCommandLine("SITE  CHPASS  bob  secret"));
        assertEquals("bob  " + M, LogMasker.maskArgument("SITE  chpass", "bob  secret"));
        assertEquals("  ", LogMasker.maskArgument("SITE PASSWD", "  "));
        assertEquals("", LogMasker.maskCommandLine(""));
        assertNull(LogMasker.maskCommandLine(null));
    }

    private static Map<String, Properties> conf(String command, String method) {
        Properties p = new Properties();
        p.setProperty("method", method);
        Map<String, Properties> commands = new HashMap<>();
        commands.put(command, p);
        return commands;
    }

    @Test
    public void testMaskedByHandlerMethod() {
        // renamed / aliased commands are recognised by their handler method
        assertEquals("bob " + M, LogMasker.maskArgument("doSITE_CHPASS", "site setpw", "bob secret"));
        assertEquals("bob " + M + " *@1.2.3.4", LogMasker.maskArgument("doSITE_ADDUSER", "site nu", "bob secret *@1.2.3.4"));
        assertEquals("grp bob " + M, LogMasker.maskArgument("doSITE_GADDUSER", "site gnu", "grp bob secret"));
        assertEquals(M, LogMasker.maskArgument("doSITE_PASSWD", "site mypw", "secret"));
        assertEquals(M, LogMasker.maskArgument("doPASS", "pass", "secret"));
        assertEquals("bob " + M, LogMasker.maskArgument("doIdent", "id", "bob secret"));
        assertEquals("bob " + M, LogMasker.maskArgument("doInvite", "inv", "bob secret"));
        assertEquals("bob " + M, LogMasker.maskArgument("doUNIdent", "unid", "bob secret"));
        assertEquals(M, LogMasker.maskArgument("doSITE_SETBLOWFISH", "site bf", "bot key"));
        // other handlers are unchanged
        assertEquals("mybot bobnick", LogMasker.maskArgument("doSITE_INVITE", "site inv", "mybot bobnick"));
        assertEquals("hello world", LogMasker.maskArgument("doSITE_TAGLINE", "site tagline", "hello world"));
        // a handler not in the table falls back to the default command name
        assertEquals("bob " + M, LogMasker.maskArgument("doSomethingElse", "site chpass", "bob secret"));
        assertEquals("bob " + M, LogMasker.maskArgument(null, "site chpass", "bob secret"));
        assertNull(LogMasker.maskArgument("doSITE_CHPASS", "site chpass", null));
    }

    @Test
    public void testCommandLineMaskedByConfiguredMethod() {
        assertEquals("SITE SETPW bob " + M,
                LogMasker.maskCommandLine("SITE SETPW bob secret", conf("site setpw", "doSITE_CHPASS")));
        assertEquals("site nu bob " + M + " *@1.2.3.4",
                LogMasker.maskCommandLine("site nu bob secret *@1.2.3.4", conf("site nu", "doSITE_ADDUSER")));
        assertEquals("id bob " + M, LogMasker.maskCommandLine("id bob secret", conf("id", "doIdent")));
        assertEquals("LOGINPW " + M, LogMasker.maskCommandLine("LOGINPW secret", conf("loginpw", "doPASS")));
        // without the configuration the renamed command is not recognised
        assertEquals("SITE SETPW bob secret", LogMasker.maskCommandLine("SITE SETPW bob secret"));
        // non-secret configured commands are unchanged, default names are still masked
        assertEquals("SITE TAGLINE a b", LogMasker.maskCommandLine("SITE TAGLINE a b", conf("site tagline", "doSITE_TAGLINE")));
        assertEquals("SITE CHPASS bob " + M, LogMasker.maskCommandLine("SITE CHPASS bob secret", conf("site tagline", "doSITE_TAGLINE")));
        assertEquals("PASS " + M, LogMasker.maskCommandLine("PASS secret", new HashMap<>()));
    }

    @Test
    public void testOtherCommandsUnchanged() {
        assertEquals("USER bob", LogMasker.maskCommandLine("USER bob"));
        assertEquals("CWD /some dir", LogMasker.maskCommandLine("CWD /some dir"));
        assertEquals("SITE WHO", LogMasker.maskCommandLine("SITE WHO"));
        assertEquals("SITE DELUSER bob", LogMasker.maskCommandLine("SITE DELUSER bob"));
        assertEquals("SITE TAGLINE hello world", LogMasker.maskCommandLine("SITE TAGLINE hello world"));
        assertEquals("SITE", LogMasker.maskCommandLine("SITE"));
        assertEquals("bob", LogMasker.maskArgument("USER", "bob"));
        assertEquals("/some dir", LogMasker.maskArgument("CWD", "/some dir"));
        assertEquals("bob secret", LogMasker.maskArgument("SITE DELUSER", "bob secret"));
        assertEquals("bob", LogMasker.maskArgument(null, "bob"));
        // "PASSWORD" or "SITE PASS" are not the PASS command
        assertEquals("PASSWORD x", LogMasker.maskCommandLine("PASSWORD x"));
        assertEquals("SITE PASS x", LogMasker.maskCommandLine("SITE PASS x"));
    }
}
