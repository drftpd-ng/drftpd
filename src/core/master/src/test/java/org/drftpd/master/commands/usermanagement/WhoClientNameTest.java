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
package org.drftpd.master.commands.usermanagement;

import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.StandardCommandManager;
import org.drftpd.master.config.ConfigManager;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.ClientName;
import org.drftpd.master.network.TransferState;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.javabeans.BeanUserManager;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ${client} is set for SITE WHO and SWHO only, not for the other commands that list connections */
public class WhoClientNameTest {

    private static final String NAME = "SecretClient/1.0";

    @TempDir
    File _root;

    private User _alice;
    private Connection _conn;
    private UserManagementHandler _handler;
    private char _direction = 'R';
    private DummyGlobalContext _context;
    private Field _config;

    private class Connection extends BaseFtpConnection {
        private final TransferState _transfer = new TransferState() {
            @Override
            public char getDirection() {
                return _direction;
            }

            @Override
            public long getXferSpeed() {
                return 1;
            }

            @Override
            public long getTransfered() {
                return 1;
            }

            @Override
            public RemoteSlave getTransferSlave() {
                return new RemoteSlave("slave1");
            }

            @Override
            public FileHandle getTransferFile() {
                return new FileHandle("/file") {
                    @Override
                    public long getSize() {
                        return 2;
                    }
                };
            }
        };
        private boolean _executing;

        Connection() {
            _user = "alice";
            _authenticated = true;
            _thread = Thread.currentThread();
        }

        @Override
        public User getUser() {
            return _alice;
        }

        @Override
        public User getUserNull(String user) {
            return null;
        }

        @Override
        public boolean isExecuting() {
            return _executing;
        }

        @Override
        public TransferState getTransferState() {
            return _transfer;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(System.getenv("DRFTPD_CONFIG_PATH") == null);
        File users = new File(_root, "users");
        File groups = new File(_root, "groups");
        File themes = new File(_root, "themes");
        assertTrue(users.mkdirs() && groups.mkdirs() && themes.mkdirs());
        BeanUserManager um = new BeanUserManager(users, groups) {
            {
                _users = new HashMap<>();
                _groups = new HashMap<>();
            }
        };
        _context = new DummyGlobalContext();
        _context.setUserManager(um);
        _config = GlobalContext.class.getDeclaredField("_config");
        _config.setAccessible(true);
        _config.set(_context, new ConfigManager() {
            @Override
            public int getMaxUsersTotal() {
                return 10;
            }
        });
        _alice = um.createUser("alice");

        StringBuilder theme = new StringBuilder();
        for (String type : new String[]{"who", "swho", "speed", "bw"}) {
            for (String line : new String[]{"up", "down", "idle", "command", "statusspeed", "statususers"}) {
                theme.append(type).append('.').append(line).append("=line[${client}]\n");
            }
        }
        theme.append("download.empty=none\nupload.empty=none\nidle.empty=none\n");
        Files.writeString(new File(themes, "who.theme.default").toPath(), theme.toString());
        StandardCommandManager manager = new StandardCommandManager();
        manager.initialize(new HashMap<>(), themes.getAbsolutePath());
        _handler = new UserManagementHandler();
        _handler.initialize("doSITE_WHO", "test", manager);

        _conn = new Connection();
        _conn.setObject(BaseFtpConnection.ADDRESS, InetAddress.getLoopbackAddress());
        ClientName.received(_conn, NAME);
    }

    /** The global context is shared by all tests, the others expect none of this config */
    @AfterEach
    void tearDown() throws IllegalAccessException {
        if (_context != null) {
            _config.set(_context, null);
        }
    }

    private CommandRequest request(String argument) {
        _conn.setObject(UserManagementHandler.CONNECTIONS, List.of(_conn));
        return new CommandRequest("WHO", argument, new DirectoryHandle("/"), "bob", _conn, new Properties());
    }

    private static String text(CommandResponse response) {
        return String.join("\n", response.getComment());
    }

    private static void hidden(CommandResponse response) {
        assertTrue(text(response).contains("line[]"), text(response));
        assertFalse(text(response).contains(NAME), text(response));
    }

    @Test
    void siteWhoAndSwhoHaveTheName() throws IOException {
        for (CommandResponse response : List.of(_handler.doSITE_WHO(request(null)), _handler.doSITE_SWHO(request(null)))) {
            List<String> lines = List.copyOf(response.getComment());
            assertTrue(lines.get(0).contains("line[" + NAME + "]"), lines.toString());
            // the two status lines at the end are about nobody
            assertTrue(lines.get(lines.size() - 1).contains("line[]"), lines.toString());
            assertTrue(lines.get(lines.size() - 2).contains("line[]"), lines.toString());
        }
    }

    @Test
    void theOtherCommandsDoNot() {
        // idle connection
        hidden(_handler.doIdlers(request(null)));
        hidden(_handler.doSpeed(request("alice")));
        hidden(_handler.doBW(request(null)));
        // busy with a transfer
        _conn._executing = true;
        hidden(_handler.doUploaders(request("")));
        _direction = 'S';
        hidden(_handler.doLeechers(request("")));
    }
}
