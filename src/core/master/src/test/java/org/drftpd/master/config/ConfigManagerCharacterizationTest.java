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
package org.drftpd.master.config;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins what a valid perms.conf (and the odd but accepted inputs: comments, blank lines, extra whitespace, case,
 * unknown directives) produced before the reload rework. These tests pass unchanged on the old ConfigManager.
 */
class ConfigManagerCharacterizationTest {
    @org.junit.jupiter.api.io.TempDir
    Path dir;

    private ConfigManager load(String content) throws IOException {
        Files.writeString(dir.resolve("perms.conf"), content, StandardCharsets.UTF_8);
        ConfigManager cm = new ConfigManager() {
            @Override
            File resolvePermsFile() {
                return dir.resolve("perms.conf").toFile();
            }

            @Override
            Properties readMainProperties() {
                return new Properties();
            }
        };
        cm.reload();
        return cm;
    }
    @Test
    void validDirectivesAreLoaded() throws IOException {
        ConfigManager cm = load("login_prompt Hello ${version}\n"
                + "max_users 12 3\n"
                + "pasv_addr 10.1.2.3\n"
                + "pasv_ports 5000-5010\n"
                + "hide_ips false\n"
                + "bouncer_ips 127.0.0.1 10.0.0.1\n"
                + "hideinstats a b\n"
                + "allow_connections_deny_reason closed for now  \n");
        assertEquals("Hello " + org.drftpd.common.util.Version.getDisplay(), cm.getLoginPrompt());
        assertEquals(12, cm.getMaxUsersTotal());
        assertEquals(3, cm.getMaxUsersExempt());
        assertEquals("10.1.2.3", cm.getPasvAddress());
        assertNotNull(cm.getPortRange());
        assertFalse(cm.getHideIps());
        assertEquals(2, cm.getBouncerIps().size());
        assertEquals("a b ", cm.getHideInStats());
        assertEquals("closed for now", cm.getAllowConnectionsDenyReason());
    }

    @Test
    void defaultsWhenNothingIsSet() throws IOException {
        ConfigManager cm = load("");
        assertEquals(org.drftpd.master.GlobalContext.VERSION + " https://github.com/drftpd-ng/drftpd", cm.getLoginPrompt());
        assertEquals(1, cm.getMaxUsersTotal());
        assertEquals(0, cm.getMaxUsersExempt());
        assertTrue(cm.getHideIps());
        assertEquals("", cm.getHideInStats());
        assertEquals(0, cm.getBouncerIps().size());
        assertThrows(NullPointerException.class, cm::getPasvAddress);
    }

    @Test
    void commentsBlankLinesAndWhitespaceAreIgnored() throws IOException {
        ConfigManager cm = load("# max_users 99 99\n\n   \n\t\nmax_users   5    2   \n   # indented comment\r\n"
                + "login_prompt   spaced prompt   \r\n");
        assertEquals(5, cm.getMaxUsersTotal());
        assertEquals(2, cm.getMaxUsersExempt());
        assertEquals("spaced prompt", cm.getLoginPrompt());
    }

    @Test
    void directiveNamesAreCaseInsensitive() throws IOException {
        ConfigManager cm = load("MAX_USERS 4 1\nHide_Ips FALSE\n");
        assertEquals(4, cm.getMaxUsersTotal());
        assertFalse(cm.getHideIps());
    }

    @Test
    void unknownDirectiveIsIgnoredAndTheRestIsLoaded() throws IOException {
        ConfigManager cm = load("max_users 7 1\nthis_directive_does_not_exist foo bar\nlogin_prompt after unknown\n");
        assertEquals(7, cm.getMaxUsersTotal());
        assertEquals("after unknown", cm.getLoginPrompt());
    }

    @Test
    void lastValueWins() throws IOException {
        ConfigManager cm = load("max_users 7 1\nmax_users 8 2\nlogin_prompt a\nlogin_prompt b\n");
        assertEquals(8, cm.getMaxUsersTotal());
        assertEquals("b", cm.getLoginPrompt());
    }

    @Test
    void trailingTokensAfterMaxUsersAreIgnored() throws IOException {
        ConfigManager cm = load("max_users 7 1 extra tokens\nhide_ips true yes\n");
        assertEquals(7, cm.getMaxUsersTotal());
        assertTrue(cm.getHideIps());
    }
}
