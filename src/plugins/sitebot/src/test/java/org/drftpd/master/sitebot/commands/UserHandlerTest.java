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
package org.drftpd.master.sitebot.commands;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.ImproperUsageException;
import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.master.commands.usermanagement.expireduser.metadata.ExpiredUserData;
import org.drftpd.master.network.Session;
import org.drftpd.master.sitebot.OutputWriter;
import org.drftpd.master.sitebot.ServiceCommand;
import org.drftpd.master.sitebot.SiteBot;
import org.drftpd.master.sitebot.SiteBotTestSupport;
import org.drftpd.master.sitebot.SiteBotTestSupport.TestUser;
import org.drftpd.master.sitebot.SiteBotTestSupport.TestUserManager;
import org.drftpd.master.sitebot.UserDetails;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

public class UserHandlerTest {

    private static final String IDENTS = "testbot|Alice!alice@alice.example.org,otherbot|Alice!alice@alice.example.org";

    private TestUserManager _um;
    private TestUser _alice;
    private SiteBot _bot;
    private UserHandler _handler;

    @BeforeEach
    public void setUp() throws Exception {
        _um = SiteBotTestSupport.installUserManager();
        _alice = _um.add("alice", "secret");
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, IDENTS);
        _bot = SiteBotTestSupport.newBot();
        _handler = new UserHandler();
        UserHandler.getThrottle().clear();
    }

    private CommandRequest ircRequest(String command, String argument) {
        return ircRequest(command, argument, null);
    }

    private CommandRequest ircRequest(String command, String argument, String ftpUser) {
        return ircRequestFrom("Mallory!mallory@mallory.example.net", command, argument, ftpUser);
    }

    private CommandRequest ircRequestFrom(String ident, String command, String argument, String ftpUser) {
        ServiceCommand session = new ServiceCommand(_bot, new ArrayList<OutputWriter>(),
                new UserDetails(ident.substring(0, ident.indexOf('!')), ident, _bot), ident, null);
        return new CommandRequest(command, argument, new DirectoryHandle("/"), ftpUser, session, new Properties());
    }

    /**
     * A request from an ftp connection logged in as ftpUser
     */
    private static CommandRequest ftpRequest(String argument, String ftpUser, Properties conf) {
        Session session = new Session() {
            @Override
            public boolean isSecure() {
                return true;
            }

            @Override
            public void printOutput(Object o) {
            }

            @Override
            public void printOutput(int code, Object o) {
            }
        };
        return new CommandRequest("SITE UNIDENT", argument, new DirectoryHandle("/"), ftpUser, session, conf);
    }

    @Test
    public void ftpUnidentOfOwnAccountNeedsNoPassword() throws Exception {
        CommandResponse response = _handler.doUNIdent(ftpRequest("alice", "alice", new Properties()));
        assertEquals("", _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
        // ftp clients wait for a final reply
        assertNotNull(response);
        assertEquals(200, response.getCode());
    }

    @Test
    public void ftpUnidentWithPasswordRepliesToo() throws Exception {
        _um.add("carol", "carolpass");
        CommandResponse response = _handler.doUNIdent(ftpRequest("alice secret", "carol", new Properties()));
        assertEquals("", _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
        assertNotNull(response);
        assertEquals(200, response.getCode());
    }

    @Test
    public void ftpUnidentOfOtherAccountNeedsPasswordWithoutPermission() {
        _um.add("carol", "carolpass");
        assertThrows(ImproperUsageException.class,
                () -> _handler.doUNIdent(ftpRequest("alice", "carol", new Properties())));
        assertEquals(IDENTS, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void ftpUnidentOfOtherAccountWithPermission() throws Exception {
        _um.add("carol", "carolpass");
        Properties conf = new Properties();
        conf.setProperty("unident.others", "-carol");
        _handler.doUNIdent(ftpRequest("alice", "carol", conf));
        assertEquals("", _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void ircUnidentOfOwnAccountStillNeedsThePassword() {
        assertThrows(ImproperUsageException.class,
                () -> _handler.doUNIdent(ircRequest("unident", "alice", "alice")));
        assertEquals(IDENTS, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void unidentNeedsThePassword() {
        assertThrows(ImproperUsageException.class, () -> _handler.doUNIdent(ircRequest("unident", "alice")));
        assertEquals(IDENTS, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void unidentWithBadPasswordKeepsTheIdent() throws Exception {
        _handler.doUNIdent(ircRequest("unident", "alice wrong"));
        assertEquals(IDENTS, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void unidentWithPasswordUnsetsTheIdent() throws Exception {
        // on IRC the reply goes through the session (printOutput), as before
        assertNull(_handler.doUNIdent(ircRequest("unident", "alice secret")));
        assertEquals("", _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    private static final String MALLORY = "Mallory!mallory@mallory.example.net";

    private void expireAlice() {
        _alice.getKeyedMap().setObject(ExpiredUserData.EXPIRES, new Date(System.currentTimeMillis() - 60000L));
    }

    @Test
    public void identLinksTheIdent() throws Exception {
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        _handler.doIdent(ircRequest("ident", "alice secret"));
        assertEquals("testbot|" + MALLORY, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void identOfExpiredUserIsRefused() throws Exception {
        expireAlice();
        _handler.doIdent(ircRequest("ident", "alice secret"));
        assertEquals(IDENTS, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void notYetExpiredUserCanIdent() throws Exception {
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        _alice.getKeyedMap().setObject(ExpiredUserData.EXPIRES, new Date(System.currentTimeMillis() + 3600000L));
        _handler.doIdent(ircRequest("ident", "alice secret"));
        assertEquals("testbot|" + MALLORY, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void inviteOfExpiredUserIsRefused() throws Exception {
        expireAlice();
        _handler.doInvite(ircRequest("invite", "alice secret"));
        assertEquals(IDENTS, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void unidentOfExpiredUserIsRefused() throws Exception {
        expireAlice();
        _handler.doUNIdent(ircRequest("unident", "alice secret"));
        assertEquals(IDENTS, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void deletedUserCannotIdent() throws Exception {
        _alice.setDeleted(true);
        _handler.doIdent(ircRequest("ident", "alice secret"));
        assertEquals(IDENTS, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    /**
     * Runs the request and returns what UserHandler logged meanwhile
     */
    private List<String> logOf(CommandRequest request) throws Exception {
        List<String> lines = new CopyOnWriteArrayList<>();
        AbstractAppender appender = new AbstractAppender("UserHandlerTest", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                lines.add(event.getMessage().getFormattedMessage());
            }
        };
        appender.start();
        Logger logger = (Logger) LogManager.getLogger(UserHandler.class);
        logger.addAppender(appender);
        try {
            if (request.getCommand().equals("invite")) {
                _handler.doInvite(request);
            } else {
                _handler.doUNIdent(request);
            }
        } finally {
            logger.removeAppender(appender);
            appender.stop();
        }
        return lines;
    }

    @Test
    public void badInviteDoesNotLogThePassword() throws Exception {
        List<String> lines = logOf(ircRequest("invite", "alice hunter2guess"));
        assertFalse(lines.isEmpty(), "the bad invite is logged");
        for (String line : lines) {
            assertFalse(line.contains("hunter2guess"), line);
        }
    }

    @Test
    public void badUnidentDoesNotLogThePassword() throws Exception {
        List<String> lines = logOf(ircRequest("unident", "alice hunter2guess"));
        for (String line : lines) {
            assertFalse(line.contains("hunter2guess"), line);
        }
    }
    @Test
    public void identRefusedAfterTooManyBadPasswords() throws Exception {
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        for (int i = 0; i < PasswordFailureThrottle.FREE_FAILURES; i++) {
            _handler.doIdent(ircRequest("ident", "alice wrong" + i));
        }
        // the right password is not even checked now
        _handler.doIdent(ircRequest("ident", "alice secret"));
        assertEquals("", _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    private static final String OWNER = "Alice!alice@alice.example.org";

    @Test
    public void rightPasswordWorks() throws Exception {
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        _handler.doIdent(ircRequestFrom(OWNER, "ident", "alice secret", null));
        assertEquals("testbot|" + OWNER, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void ownerIdentNotBlockedWhileAnotherRequesterKeepsFailing() throws Exception {
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        for (int i = 0; i < PasswordFailureThrottle.FREE_FAILURES * 10; i++) {
            _handler.doIdent(ircRequest("ident", "alice wrong" + i));
        }
        _handler.doIdent(ircRequestFrom(OWNER, "ident", "alice secret", null));
        assertEquals("testbot|" + OWNER, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void ownerInviteNotBlockedWhileManyHostsKeepFailing() throws Exception {
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        for (int i = 0; i < PasswordFailureThrottle.FREE_FAILURES * 10; i++) {
            _handler.doInvite(ircRequestFrom("N" + i + "!u" + i + "@host" + i + ".example.net", "invite", "alice wrong", null));
        }
        _handler.doInvite(ircRequestFrom(OWNER, "invite", "alice secret", null));
        assertEquals("testbot|" + OWNER, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void changingNickAndUserOnTheSameHostStaysThrottled() throws Exception {
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        for (int i = 0; i < PasswordFailureThrottle.FREE_FAILURES; i++) {
            _handler.doIdent(ircRequestFrom("N" + i + "!u" + i + "@mallory.example.net", "ident", "alice wrong", null));
        }
        _handler.doIdent(ircRequestFrom("Fresh!fresh@mallory.example.net", "ident", "alice secret", null));
        assertEquals("", _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void rightPasswordForOwnAccountDoesNotClearFailures() throws Exception {
        _um.add("mallory", "mine");
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        for (int i = 0; i < PasswordFailureThrottle.FREE_FAILURES - 1; i++) {
            _handler.doIdent(ircRequest("ident", "alice wrong" + i));
        }
        _handler.doIdent(ircRequest("ident", "mallory mine"));
        _handler.doIdent(ircRequest("ident", "alice wrong"));
        _handler.doIdent(ircRequest("ident", "alice secret"));
        assertEquals("", _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void ircFailuresAreCountedPerHost() {
        assertEquals("irchost:mallory.example.net",
                UserHandler.senderKey(ircRequestFrom("A!a@Mallory.Example.NET", "ident", "x y", null)));
        assertEquals(UserHandler.senderKey(ircRequestFrom("A!a@h.example.net", "ident", "x y", null)),
                UserHandler.senderKey(ircRequestFrom("B!b@h.example.net", "ident", "x y", null)));
    }

    private String key(String ident) {
        return UserHandler.senderKey(ircRequestFrom(ident, "ident", "x y", null));
    }

    @Test
    public void ipv6HostsAreCountedPerSlash64() {
        assertEquals(key("A!a@2001:db8:1:2::1"), key("B!b@2001:DB8:1:2:ffff:eeee:dddd:9"));
        assertNotEquals(key("A!a@2001:db8:1:2::1"), key("A!a@2001:db8:1:3::1"));
        // names and IPv4 are kept whole
        assertNotEquals(key("A!a@a.example.net"), key("A!a@b.example.net"));
        assertNotEquals(key("A!a@192.0.2.1"), key("A!a@192.0.2.2"));
        // something that is not an IPv6 literal is never looked up, it stays a host name
        assertEquals("irchost:cafe:babe:not:an:address:at:all:x", key("A!a@cafe:babe:not:an:address:at:all:x"));
    }

    @Test
    public void changingAddressInsideTheSame64StaysThrottled() throws Exception {
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        for (int i = 0; i < PasswordFailureThrottle.FREE_FAILURES; i++) {
            _handler.doIdent(ircRequestFrom("N!u@2001:db8:0:7::" + (i + 1), "ident", "alice wrong", null));
        }
        _handler.doIdent(ircRequestFrom("N!u@2001:db8:0:7::abcd", "ident", "alice secret", null));
        assertEquals("", _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void unknownHostsDoNotShareOneBucket() throws Exception {
        assertNotEquals(key("A!a@"), key("B!b@"));
        assertNotEquals(key("A!a@null"), key("B!b@null"));
        assertNotEquals(key("A!a@NULL"), key("B!b@null"));
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        for (int i = 0; i < PasswordFailureThrottle.FREE_FAILURES * 3; i++) {
            _handler.doIdent(ircRequestFrom("Mallory!m@null", "ident", "alice wrong", null));
        }
        _handler.doIdent(ircRequestFrom("Alice!alice@null", "ident", "alice secret", null));
        assertEquals("testbot|Alice!alice@null", _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void manyRequestersFailingForOneAccountAreReportedButNotBlocked() throws Exception {
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        List<String> warnings = new CopyOnWriteArrayList<>();
        AbstractAppender appender = new AbstractAppender("UserHandlerWarnTest", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel() == org.apache.logging.log4j.Level.WARN) {
                    warnings.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        appender.start();
        Logger logger = (Logger) LogManager.getLogger(UserHandler.class);
        logger.addAppender(appender);
        try {
            for (int i = 0; i < PasswordFailureThrottle.WARN_REQUESTERS * 2; i++) {
                _handler.doIdent(ircRequestFrom("N" + i + "!u@host" + i + ".example.net", "ident", "alice hunter2guess", null));
            }
        } finally {
            logger.removeAppender(appender);
            appender.stop();
        }
        long reports = warnings.stream().filter(l -> l.contains("alice") && l.contains("different")).count();
        assertEquals(1, reports, warnings.toString());
        for (String line : warnings) {
            assertFalse(line.contains("hunter2guess"), line);
        }
        _handler.doIdent(ircRequestFrom(OWNER, "ident", "alice secret", null));
        assertEquals("testbot|" + OWNER, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void inviteRefusedAfterTooManyBadPasswords() throws Exception {
        for (int i = 0; i < PasswordFailureThrottle.FREE_FAILURES; i++) {
            _handler.doInvite(ircRequest("invite", "alice wrong" + i));
        }
        _handler.doInvite(ircRequest("invite", "alice secret"));
        assertEquals(IDENTS, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void fewerFailuresThenRightPasswordStillWorks() throws Exception {
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        for (int i = 0; i < PasswordFailureThrottle.FREE_FAILURES - 1; i++) {
            _handler.doIdent(ircRequest("ident", "alice wrong"));
        }
        _handler.doIdent(ircRequest("ident", "alice secret"));
        assertEquals("testbot|" + MALLORY, _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }
}
