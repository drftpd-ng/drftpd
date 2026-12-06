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
package org.drftpd.master.commands;

import com.google.common.collect.MultimapBuilder;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.drftpd.master.network.Session;
import org.drftpd.master.util.LogMasker;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A command that throws must not leave its password in the "Command ... failed" log line.
 */
public class StandardCommandManagerLogTest {

    public static class ThrowingCommand extends CommandInterface {
        public CommandResponse doFail(CommandRequest request) {
            throw new IllegalStateException("handler failure");
        }

        public CommandResponse doSITE_CHPASS(CommandRequest request) {
            throw new IllegalStateException("handler failure");
        }
    }

    static class StubSession extends Session {
        @Override
        public boolean isSecure() {
            return false;
        }

        @Override
        public void printOutput(Object o) {
        }

        @Override
        public void printOutput(int code, Object o) {
        }
    }

    static class CapturingAppender extends AbstractAppender {
        final List<LogEvent> events = new ArrayList<>();

        CapturingAppender() {
            super("capture", null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public synchronized void append(LogEvent event) {
            events.add(event.toImmutable());
        }
    }

    private CapturingAppender _appender;
    private Logger _logger;
    private Level _oldLevel;

    @BeforeEach
    public void setUp() {
        _appender = new CapturingAppender();
        _appender.start();
        _logger = (Logger) LogManager.getLogger(StandardCommandManager.class);
        _oldLevel = _logger.getLevel();
        _logger.addAppender(_appender);
        _logger.setLevel(Level.ERROR);
    }

    @AfterEach
    public void tearDown() {
        _logger.removeAppender(_appender);
        _logger.setLevel(_oldLevel);
        _appender.stop();
    }

    private CommandResponseInterface runFailing(String command, String argument) throws Exception {
        return runFailing(command, "doFail", argument);
    }

    private CommandResponseInterface runFailing(String command, String method, String argument) throws Exception {
        StandardCommandManager manager = new StandardCommandManager();
        ThrowingCommand cmd = new ThrowingCommand();
        cmd.initialize(method, "test", manager);
        // This test is about the "failed" log line of the handler, not about hooks: drop the hooks that
        // initialize() attached (e.g. the "*" PermissionPreHook). Without a running master they throw,
        // and since a failing pre hook denies the request (550) the handler would never run.
        for (String hooks : new String[]{"_preHooks", "_postHooks"}) {
            Field h = CommandInterface.class.getDeclaredField(hooks);
            h.setAccessible(true);
            h.set(cmd, MultimapBuilder.treeKeys().linkedListValues().build());
        }
        // CommandRequest stores the command in lower case
        Map<String, CommandInstanceContainer> commands = new HashMap<>();
        commands.put(command.toLowerCase(), new CommandInstanceContainer(ThrowingCommand.class.getMethod(method, CommandRequest.class), cmd));
        Field f = StandardCommandManager.class.getDeclaredField("_commands");
        f.setAccessible(true);
        f.set(manager, commands);

        StubSession session = new StubSession();
        HashMap<String, Properties> conf = new HashMap<>();
        conf.put(command.toLowerCase(), new Properties());
        session.setCommands(conf);
        return manager.execute(new CommandRequest(command, argument, new DirectoryHandle("/"), "siteop", session, new Properties()));
    }

    private String failedLine() {
        for (LogEvent e : _appender.events) {
            String msg = e.getMessage().getFormattedMessage();
            if (msg.contains("failed:")) {
                return msg;
            }
        }
        return null;
    }

    @Test
    public void testFailedChpassDoesNotLogPassword() throws Exception {
        CommandResponseInterface response = runFailing("SITE CHPASS", "bob hunter2secret");
        assertEquals(540, response.getCode());
        String line = failedLine();
        assertNotNull(line);
        assertFalse(line.contains("hunter2secret"), line);
        assertTrue(line.contains("site chpass") && line.contains("bob " + LogMasker.MASK), line);
        // the stack trace is still logged
        assertTrue(_appender.events.stream().anyMatch(e -> e.getThrown() instanceof IllegalStateException));
    }

    @Test
    public void testFailedAddUserDoesNotLogPassword() throws Exception {
        runFailing("SITE ADDUSER", "bob hunter2secret *@127.0.0.1");
        String line = failedLine();
        assertNotNull(line);
        assertFalse(line.contains("hunter2secret"), line);
        assertTrue(line.contains("bob " + LogMasker.MASK + " *@127.0.0.1"), line);
    }

    @Test
    public void testFailedRenamedChpassDoesNotLogPassword() throws Exception {
        // a site can give the command another name, the handler method is what counts
        runFailing("SITE SETPW", "doSITE_CHPASS", "bob hunter2secret");
        String line = failedLine();
        assertNotNull(line);
        assertFalse(line.contains("hunter2secret"), line);
        assertTrue(line.contains("site setpw") && line.contains("bob " + LogMasker.MASK), line);
    }

    @Test
    public void testFailedOtherCommandKeepsArgument() throws Exception {
        runFailing("SITE TAGLINE", "hello world");
        String line = failedLine();
        assertNotNull(line);
        assertTrue(line.contains("'hello world'"), line);
    }
}
