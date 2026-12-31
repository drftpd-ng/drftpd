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
package org.drftpd.master.commands.glftpd;

import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.glftpd.PermissionGroups;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.usermanager.javabeans.BeanUserManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GlftpdImportTest {

    private static final Path SAMPLE = Path.of("src/test/resources/glftpd-sample");

    @TempDir
    Path dir;

    private BeanUserManager _users;
    private Path _files;

    @BeforeEach
    void setUp() throws IOException {
        Path users = Files.createDirectories(dir.resolve("users"));
        Path groups = Files.createDirectories(dir.resolve("groups"));
        _users = new BeanUserManager(users.toFile(), groups.toFile()) {
            {
                _users = new HashMap<>();
                _groups = new HashMap<>();
            }
        };
        new DummyGlobalContext().setUserManager(_users);
        _files = dir.resolve("glftpd-import");
        try (Stream<Path> paths = Files.walk(SAMPLE)) {
            for (Path path : paths.toList()) {
                Path target = _files.resolve(SAMPLE.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(path, target);
                }
            }
        }
    }

    private CommandResponse run(boolean apply) {
        return GlftpdImport.run(_files, _users, new Properties(), PermissionGroups.Rights.NONE, apply);
    }

    private static String text(CommandResponse response) {
        return String.join("\n", response.getComment());
    }

    @Test
    void withoutApplyNothingIsWritten() {
        CommandResponse response = run(false);
        assertEquals(200, response.getCode());
        assertTrue(text(response).contains("Nothing was changed"), text(response));
        assertFalse(Files.exists(_files.resolve(GlftpdImport.PERMISSION_FILE)));
        assertEquals(0, dir.resolve("users").toFile().list().length);
        assertFalse(text(response).contains("0a1b2c3d"));
    }

    @Test
    void applyCreatesTheAccountsAndNeverOverwritesThePermissionFile() throws Exception {
        CommandResponse response = run(true);
        assertEquals(200, response.getCode());
        assertFalse(text(response).contains("0a1b2c3d"));
        assertTrue(dir.resolve("users").resolve("alice.json").toFile().exists());
        Path permissions = _files.resolve(GlftpdImport.PERMISSION_FILE);
        assertTrue(Files.readAllLines(permissions).contains("download * *"));

        Files.write(permissions, List.of("edited"));
        String again = text(run(true));
        assertTrue(again.contains("exists, not overwritten"), again);
        assertTrue(again.contains("Created 0 users and 0 groups"), again);
        assertEquals(List.of("edited"), Files.readAllLines(permissions));
    }

    @Test
    void withoutTheFilesItSaysWhatToCopy() {
        CommandResponse response = GlftpdImport.run(dir.resolve("none"), _users, new Properties(), PermissionGroups.Rights.NONE, true);
        assertEquals(550, response.getCode());
        assertTrue(response.getMessage().contains("glftpd-import/glftpd.conf"), response.getMessage());
    }

    @Test
    void theShippedCommandIsForSiteopsOnly() throws IOException {
        String conf = Files.readString(Path.of("src/main/resources/master/config/commands/ftp/core.conf.dist"))
                .replace("\r", "");
        String block = conf.substring(conf.indexOf("SITE GLFTPDIMPORT {"));
        assertTrue(block.substring(0, block.indexOf('}')).contains("\nperms =siteop\n"), block);
    }
}
