/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.master.util;

import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How a line from an FTP client is split into the command and its argument */
public class FtpRequestTest {

    private static void check(String line, String commandLine, String command, String argument) {
        FtpRequest request = new FtpRequest(line);
        assertEquals(commandLine, request.getCommandLine());
        assertEquals(command, request.getCommand());
        assertEquals(argument, request.getArgument());
        assertEquals(argument != null, request.hasArgument());
    }

    @Test
    public void testCommandAlone() {
        check("PASV", "PASV", "PASV", null);
        check("noop", "noop", "NOOP", null);
        check("", "", "", null);
        check("   ", "", "", null);
    }

    @Test
    public void testArgumentStaysAsItIs() {
        check("retr /Dir/File Name.rar", "retr /Dir/File Name.rar", "RETR", "/Dir/File Name.rar");
        check("STOR  two  spaces", "STOR  two  spaces", "STOR", " two  spaces");
        check("CWD a\tb", "CWD a\tb", "CWD", "a\tb");
    }

    @Test
    public void testLineIsTrimmed() {
        check("  LIST -al \r\n", "LIST -al", "LIST", "-al");
        check("LIST \t", "LIST", "LIST", null);
        // Only characters up to the space are dropped, not every kind of white space
        check("CWD dir\u2003", "CWD dir\u2003", "CWD", "dir\u2003");
    }

    @Test
    public void testTabDoesNotEndTheCommand() {
        check("RETR\tfile", "RETR\tfile", "RETR\tFILE", null);
    }

    @Test
    public void testSiteTakesItsSubcommand() {
        check("SITE", "SITE", "SITE", null);
        check("site who", "site who", "SITE WHO", null);
        check("Site chown Bob /A b", "Site chown Bob /A b", "SITE CHOWN", "Bob /A b");
        check("site who  x", "site who  x", "SITE WHO", " x");
    }

    @Test
    public void testSiteWithTwoSpaces() {
        check("site  who", "site  who", "SITE ", "who");
    }

    @Test
    public void testOnlyTheWordSiteIsSpecial() {
        check("SITEX who a", "SITEX who a", "SITEX", "who a");
        check("STAT site who", "STAT site who", "STAT", "site who");
    }

    @Test
    public void testNullIsRefused() {
        assertThrows(NullPointerException.class, () -> new FtpRequest(null));
    }

    @Test
    public void testUpperCaseDoesNotDependOnTheLocale() {
        Locale before = Locale.getDefault();
        try {
            // Turkish has a capital i with a dot
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            check("site invite me", "site invite me", "SITE INVITE", "me");
            check("list", "list", "LIST", null);
        } finally {
            Locale.setDefault(before);
        }
    }

    @Test
    public void testHasArgument() {
        assertTrue(new FtpRequest("USER me").hasArgument());
        assertFalse(new FtpRequest("QUIT").hasArgument());
        assertNull(new FtpRequest("QUIT").getArgument());
    }
}
