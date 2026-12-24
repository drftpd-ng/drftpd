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
package org.drftpd.master.network;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.CommandResponseInterface;
import org.drftpd.master.commands.StandardCommandManager;
import org.drftpd.master.commands.dummy.Dummy;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** CLNT: the client name kept in the session and logged at login */
public class ClientNameTest {

    private final List<String> _lines = new ArrayList<>();
    private AbstractAppender _appender;
    private Logger _logger;
    private Level _oldLevel;
    private TestConnection _conn;

    static class TestConnection extends BaseFtpConnection {
        void login(String user) {
            _user = user;
            _authenticated = true;
            ClientName.loggedIn(this);
        }
    }

    @BeforeEach
    void setUp() {
        _conn = new TestConnection();
        _appender = new AbstractAppender("clnt-capture", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                _lines.add(event.getLevel() + " " + event.getMessage().getFormattedMessage());
            }
        };
        _appender.start();
        _logger = (Logger) LogManager.getLogger(ClientName.class);
        _oldLevel = _logger.getLevel();
        _logger.addAppender(_appender);
        _logger.setLevel(Level.INFO);
    }

    @AfterEach
    void tearDown() {
        _logger.removeAppender(_appender);
        _logger.setLevel(_oldLevel);
        _appender.stop();
    }

    private CommandResponse send(String command, String argument) {
        Dummy dummy = new Dummy();
        return dummy.doDUMMY(new CommandRequest(command, argument, new DirectoryHandle("/"), _conn.getUsername(),
                _conn, new Properties()));
    }

    @Test
    void sentBeforeLoginIsLoggedAtLogin() {
        assertEquals(200, send("CLNT", "FileZilla 3.67.0").getCode());
        assertTrue(_lines.isEmpty(), "nothing is logged without a login: " + _lines);
        _conn.login("alice");
        assertEquals(List.of("INFO 'alice' uses FTP client 'FileZilla 3.67.0'"), _lines);
    }

    @Test
    void sentAfterLoginIsLoggedThen() {
        _conn.login("alice");
        assertTrue(_lines.isEmpty());
        CommandResponse reply = send("CLNT", "lftp/4.9.2");
        assertEquals(200, reply.getCode());
        assertEquals("Command okay", reply.getMessage());
        assertEquals("lftp/4.9.2", ClientName.get(_conn));
        assertEquals(List.of("INFO 'alice' uses FTP client 'lftp/4.9.2'"), _lines);
    }

    @Test
    void neverSent() {
        _conn.login("alice");
        send("CLNT", null);
        send("CLNT", "   ");
        assertEquals("", ClientName.get(_conn));
        assertNull(ClientName.takeForAnnounce(_conn));
        assertTrue(_lines.isEmpty(), _lines.toString());
    }

    @Test
    void noopIsNotAName() {
        send("NOOP", "something");
        assertEquals("", ClientName.get(_conn));
    }

    @Test
    void repeatsAreNotLoggedAndChangesAreCapped() {
        _conn.login("alice");
        for (int i = 0; i < 50; i++) {
            send("CLNT", "same");
        }
        assertEquals(1, _lines.size(), _lines.toString());
        for (int i = 0; i < 50; i++) {
            send("CLNT", "other " + i);
        }
        assertEquals(1 + ClientName.MAX_CHANGES, _lines.size(), _lines.toString());
        assertEquals("INFO 'alice' changed the FTP client name to 'other 0'", _lines.get(1));
        // an empty name in between does not reset anything
        send("CLNT", "");
        send("CLNT", "back again");
        assertEquals(1 + ClientName.MAX_CHANGES, _lines.size(), _lines.toString());
        // a new login on the same connection starts over
        _conn.login("alice");
        assertEquals(2 + ClientName.MAX_CHANGES, _lines.size(), _lines.toString());
    }

    @Test
    void takenForTheAnnounceOncePerLogin() {
        send("CLNT", "one");
        assertNull(ClientName.takeForAnnounce(_conn), "not logged in");
        _conn.login("alice");
        assertEquals("one", ClientName.takeForAnnounce(_conn));
        send("CLNT", "two");
        assertNull(ClientName.takeForAnnounce(_conn));
        _conn.login("alice");
        assertEquals("two", ClientName.takeForAnnounce(_conn));
    }

    @Test
    void hostileText() {
        // CR/LF, IRC formatting, CTCP, DEL and C1 controls
        assertEquals("evilINFO faked4,5redx",
                ClientName.sanitize("evil\r\nINFO faked\u0002\u00034,5red\u000f\u001f\u001d\u0016\u0001\u0000\u007f\u0085x"));
        // direction and format characters, as Unicode and as the UTF-8 bytes read as ISO-8859-1
        assertEquals("abc", ClientName.sanitize("a\u202eb\u2066\u200b\ufeffc"));
        assertEquals("ab", ClientName.sanitize("a\u00e2\u0080\u00aeb"));
        // nothing a theme could evaluate
        assertEquals("{user} {bold} {a:-b}", ClientName.sanitize("${user} $${bold} ${a:-b}"));
        String big = ClientName.sanitize("  " + "x".repeat(10240));
        assertEquals("x".repeat(ClientName.MAX_LENGTH), big);
        char[] spaces = new char[ClientName.MAX_LENGTH - 1];
        Arrays.fill(spaces, ' ');
        assertEquals("a", ClientName.sanitize("a" + new String(spaces) + "b"));
        assertEquals("", ClientName.sanitize("\u0002\u0003\r\n "));
        assertEquals("", ClientName.sanitize(null));
    }

    @Test
    void hostileTextOnlyMakesOneCleanLine() {
        send("CLNT", "x\r\nERROR forged\u0007 ${user} {}");
        _conn.login("alice");
        assertEquals(List.of("INFO 'alice' uses FTP client 'xERROR forged {user} {}'"), _lines);
    }

    /** CLNT from the shipped configuration, run by the command manager with its permission check, without a user */
    @Test
    void shippedConfigurationAllowsClntBeforeLogin(@TempDir Path conf, @TempDir Path themes) throws IOException {
        Assumptions.assumeTrue(System.getenv("DRFTPD_CONFIG_PATH") == null);
        try (InputStream dist = getClass().getResourceAsStream("/master/config/commands/ftp/core.conf.dist")) {
            Files.copy(dist, conf.resolve("core.conf.dist"));
        }
        Properties clnt = GlobalContext.loadCommandConfig(conf.toAbsolutePath().toString()).get("clnt");

        assertEquals(200, execute(clnt, themes, "FlashFXP 5.4").getCode());
        assertEquals("FlashFXP 5.4", ClientName.get(_conn));
        assertTrue(_lines.isEmpty(), "nothing is logged without a login: " + _lines);

        // the line of earlier versions, kept by an installation with its own core.conf
        clnt.setProperty("perms", "*");
        assertEquals(500, execute(clnt, themes, "refused").getCode());
        assertEquals("FlashFXP 5.4", ClientName.get(_conn));
    }

    private CommandResponseInterface execute(Properties clnt, Path themes, String argument) {
        HashMap<String, Properties> commands = new HashMap<>();
        commands.put("clnt", clnt);
        StandardCommandManager manager = new StandardCommandManager();
        manager.initialize(commands, themes.toAbsolutePath().toString());
        _conn.setCommands(commands);
        return manager.execute(new CommandRequest("CLNT", argument, new DirectoryHandle("/"), null, _conn, clnt));
    }

    /**
     * An upgrade keeps the commands configuration of the admin, where CLNT is mapped to Dummy.
     */
    @Test
    void oldCommandsConfiguration(@TempDir Path conf, @TempDir Path themes) throws IOException {
        Assumptions.assumeTrue(System.getenv("DRFTPD_CONFIG_PATH") == null);
        StringBuilder sb = new StringBuilder();
        for (String command : new String[]{"CLNT", "NOOP"}) {
            sb.append(command).append(" {\nplugin org.drftpd.master.commands.dummy\nclass Dummy\n")
                    .append("method doDUMMY\nperms *\n}\n\n");
        }
        Files.writeString(conf.resolve("core.conf"), sb.toString());
        HashMap<String, Properties> commands = GlobalContext.loadCommandConfig(conf.toAbsolutePath().toString());
        StandardCommandManager manager = new StandardCommandManager();
        manager.initialize(commands, themes.toAbsolutePath().toString());

        Dummy clnt = (Dummy) manager.getCommandHandlersMap().get("clnt").getCommandInterfaceInstance();
        List<String> feat = Arrays.asList(clnt.getFeatReplies());
        assertTrue(feat.contains("CLNT"), feat.toString());

        clnt.doDUMMY(new CommandRequest("CLNT", "WinSCP-release-6.3", new DirectoryHandle("/"), null, _conn,
                commands.get("clnt")));
        assertEquals("WinSCP-release-6.3", ClientName.get(_conn));
    }
}
