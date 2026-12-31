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
package org.drftpd.speedtest.master.hooks;

import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.dataconnection.DataConnectionHandler;
import org.drftpd.master.network.Session;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Uploads to a speedtest path are deleted, so only the configured directory and what is below it may match.
 */
public class SpeedTestPostHookTest {

    private static final Path CONF = Path.of("config", "plugins", "speedtest.conf");

    @AfterEach
    void tearDown() throws IOException {
        Files.deleteIfExists(CONF);
    }

    private static Session session() {
        return new Session() {
            @Override
            public User getUserNull(String user) {
                return null;
            }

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
        };
    }

    /** Whether an upload to dir is taken as a speedtest (and deleted) with these lines in speedtest.conf. */
    private static boolean isDeleted(String conf, String dir) throws IOException {
        Files.createDirectories(CONF.getParent());
        Files.writeString(CONF, conf);
        boolean[] deleted = new boolean[1];
        FileHandle file = new FileHandle(dir.equals("/") ? "/test.bin" : dir + "/test.bin") {
            @Override
            public void deleteUnchecked() {
                deleted[0] = true;
            }
        };
        CommandRequest request = new CommandRequest("STOR", "test.bin", new DirectoryHandle(dir), "user", session(),
                new Properties());
        CommandResponse response = new CommandResponse(426, "Transfer aborted");
        response.setObject(DataConnectionHandler.TRANSFER_FILE, file);
        new SpeedTestPostHook().doSTORPostHook(request, response);
        return deleted[0];
    }

    @Test
    void thePathAndWhatIsBelowItMatch() throws IOException {
        assertTrue(isDeleted("path.1=/SPEEDTEST\n", "/SPEEDTEST"));
        assertTrue(isDeleted("path.1=/SPEEDTEST\n", "/SPEEDTEST/user/sub"));
        assertTrue(isDeleted("path.1=/A\npath.2=/SPEEDTEST\n", "/SPEEDTEST"));
    }

    @Test
    void aDirectoryWithALongerNameDoesNotMatch() throws IOException {
        assertFalse(isDeleted("path.1=/SPEEDTEST\n", "/SPEEDTEST2"));
        assertFalse(isDeleted("path.1=/SPEEDTEST\n", "/SPEEDTEST-archive/sub"));
        assertFalse(isDeleted("path.1=/SPEEDTEST\n", "/"));
    }

    @Test
    void aTrailingSlashChangesNothing() throws IOException {
        for (String conf : new String[]{"path.1=/SPEEDTEST/\n", "path.1=/SPEEDTEST//\n"}) {
            assertTrue(isDeleted(conf, "/SPEEDTEST"), conf);
            assertTrue(isDeleted(conf, "/SPEEDTEST/sub"), conf);
            assertFalse(isDeleted(conf, "/SPEEDTEST2"), conf);
        }
    }

    @Test
    void theRootMatchesEveryDirectory() throws IOException {
        assertTrue(isDeleted("path.1=/\n", "/"));
        assertTrue(isDeleted("path.1=/\n", "/ANY/dir"));
    }

    @Test
    void anEmptyPathMatchesNothing() throws IOException {
        assertFalse(isDeleted("path.1=\n", "/APPS/rel"));
        assertTrue(isDeleted("path.1=\npath.2=/SPEEDTEST\n", "/SPEEDTEST"));
    }

    @Test
    void theComparisonStaysCaseSensitive() throws IOException {
        assertFalse(isDeleted("path.1=/SPEEDTEST\n", "/speedtest"));
    }
}
