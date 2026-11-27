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
import org.drftpd.master.commands.ImproperUsageException;
import org.drftpd.master.commands.usermanagement.UserManagement;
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
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

public class UserHandlerTest {

    private static final String IDENTS = "testbot|Alice!alice@alice.example.org,otherbot|Alice!alice@alice.example.org";

    private TestUser _alice;
    private SiteBot _bot;
    private UserHandler _handler;

    @BeforeEach
    public void setUp() throws Exception {
        TestUserManager um = SiteBotTestSupport.installUserManager();
        _alice = um.add("alice", "secret");
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, IDENTS);
        _bot = SiteBotTestSupport.newBot();
        _handler = new UserHandler();
    }

    private CommandRequest ircRequest(String command, String argument) {
        String ident = "Mallory!mallory@mallory.example.net";
        ServiceCommand session = new ServiceCommand(_bot, new ArrayList<OutputWriter>(),
                new UserDetails("Mallory", ident, _bot), ident, null);
        return new CommandRequest(command, argument, new DirectoryHandle("/"), null, session, new Properties());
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
        _handler.doUNIdent(ircRequest("unident", "alice secret"));
        assertEquals("", _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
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
}
