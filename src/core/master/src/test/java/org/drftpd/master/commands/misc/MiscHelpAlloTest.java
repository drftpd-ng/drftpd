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
package org.drftpd.master.commands.misc;

import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandInstanceContainer;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponseInterface;
import org.drftpd.master.commands.StandardCommandManager;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.tests.DummyUser;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** HELP, ALLO and the RFC 775 X commands, with the entries of the shipped core.conf.dist */
public class MiscHelpAlloTest {

    private static final String[][] ALIASES = {
            {"xcwd", "cwd"}, {"xcup", "cdup"}, {"xpwd", "pwd"}, {"xmkd", "mkd"}, {"xrmd", "rmd"}};

    @TempDir
    Path _conf;

    @TempDir
    Path _themes;

    private HashMap<String, Properties> _dist;
    private HashMap<String, Properties> _commands;
    private StandardCommandManager _manager;
    private TestConnection _conn;

    /** A connection where "alice", in no group, is the only user */
    static class TestConnection extends BaseFtpConnection {
        private final DummyUser _alice = new DummyUser("alice");

        @Override
        public User getUserNull(String user) {
            return "alice".equals(user) ? _alice : null;
        }
    }

    @BeforeEach
    void setUp() throws IOException {
        Assumptions.assumeTrue(System.getenv("DRFTPD_CONFIG_PATH") == null);
        try (InputStream dist = getClass().getResourceAsStream("/master/config/commands/ftp/core.conf.dist")) {
            Files.copy(dist, _conf.resolve("core.conf.dist"));
        }
        _dist = GlobalContext.loadCommandConfig(_conf.toAbsolutePath().toString());
        _commands = new HashMap<>();
        for (String name : new String[]{"allo", "help", "noop", "clnt", "cwd", "xcwd", "pwd", "xpwd", "cdup", "xcup",
                "dele", "idnt", "pass", "site help"}) {
            assertNotNull(_dist.get(name), name);
            _commands.put(name, _dist.get(name));
        }
        // refused to alice
        _commands.get("dele").setProperty("perms", "=siteop");
        _manager = new StandardCommandManager();
        _manager.initialize(_commands, _themes.toAbsolutePath().toString());
        _conn = new TestConnection();
        _conn.setCommands(_commands);
    }

    private CommandResponseInterface execute(String command, String argument, String user) {
        return _manager.execute(new CommandRequest(command, argument, new DirectoryHandle("/"), user, _conn,
                _commands.get(command.toLowerCase())));
    }

    @Test
    void aliasesHaveTheEntryOfTheirOriginal() {
        for (String[] alias : ALIASES) {
            assertNotNull(_dist.get(alias[0]), alias[0]);
            assertEquals(_dist.get(alias[1]), _dist.get(alias[0]), alias[0]);
        }
    }

    @Test
    void aliasesReplyAsTheirOriginal() {
        for (String[] alias : new String[][]{{"xpwd", "pwd"}, {"xcup", "cdup"}, {"xcwd", "cwd"}}) {
            CommandResponseInterface original = execute(alias[1], null, "alice");
            CommandResponseInterface reply = execute(alias[0], null, "alice");
            assertEquals(original.getCode(), reply.getCode(), alias[0]);
            assertEquals(original.getMessage(), reply.getMessage(), alias[0]);
        }
    }

    @Test
    void newCommandsAreHiddenFromSiteHelp() {
        List<String> noHelp = List.of(_dist.get("site help").getProperty("nohelp").toLowerCase().split(","));
        for (String name : new String[]{"allo", "help", "xcwd", "xcup", "xpwd", "xmkd", "xrmd"}) {
            assertTrue(noHelp.contains(name), name);
        }
    }

    @Test
    void allo() {
        CommandResponseInterface reply = execute("ALLO", "1024 R 128", "alice");
        assertEquals(202, reply.getCode());
        assertEquals("No storage allocation necessary.", reply.getMessage());
    }

    @Test
    void notAdvertisedInFeat() {
        List<String> feat = new ArrayList<>();
        for (CommandInstanceContainer command : _manager.getCommandHandlersMap().values()) {
            String[] replies = command.getCommandInterfaceInstance().getFeatReplies();
            if (replies != null) {
                feat.addAll(List.of(replies));
            }
        }
        assertTrue(feat.contains("CLNT"), feat.toString());
        assertFalse(feat.contains("ALLO"), feat.toString());
        assertFalse(feat.contains("HELP"), feat.toString());
    }

    @Test
    void helpListsTheCommandsOfTheUser() {
        CommandResponseInterface reply = execute("HELP", null, "alice");
        assertEquals(214, reply.getCode());
        assertEquals("Use SITE HELP for the SITE commands.", reply.getMessage());
        // sorted, without DELE (refused), IDNT (before login only) and the SITE commands
        assertEquals(List.of("The following commands are recognized:",
                "ALLO CDUP CLNT CWD HELP NOOP PASS PWD", "XCUP XCWD XPWD"), new ArrayList<>(reply.getComment()));
    }

    @Test
    void helpForOneCommand() {
        CommandResponseInterface known = execute("HELP", " xCwd ", "alice");
        assertEquals(214, known.getCode());
        assertEquals("The XCWD command is supported.", known.getMessage());

        CommandResponseInterface refused = execute("HELP", "DELE", "alice");
        CommandResponseInterface unknown = execute("HELP", "bad\rx\n250 forged", "alice");
        assertEquals(502, refused.getCode());
        assertEquals(502, unknown.getCode());
        assertEquals(unknown.getMessage(), refused.getMessage());
        assertTrue(unknown.getComment().isEmpty(), unknown.getComment().toString());

        for (String argument : new String[]{"site", "SITE WHO"}) {
            assertEquals("Use SITE HELP for the SITE commands.", execute("HELP", argument, "alice").getMessage());
        }
    }

    @Test
    void helpNeedsALogin() {
        assertEquals(500, execute("HELP", null, null).getCode());
    }
}
