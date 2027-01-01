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
package org.drftpd.master.commands.dir;

import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.StandardCommandManager;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** FEAT lists the RFC 3659 commands that the shipped command configuration has. */
class FeatSizeMdtmRestTest {

    @Test
    void sizeMdtmAndRestAreListed(@TempDir Path conf, @TempDir Path themes) throws Exception {
        Assumptions.assumeTrue(System.getenv("DRFTPD_CONFIG_PATH") == null);
        try (InputStream dist = getClass().getResourceAsStream("/master/config/commands/ftp/core.conf.dist")) {
            Files.copy(dist, conf.resolve("core.conf.dist"));
        }
        HashMap<String, Properties> all = GlobalContext.loadCommandConfig(conf.toAbsolutePath().toString());
        HashMap<String, Properties> commands = new HashMap<>();
        for (String name : new String[]{"size", "mdtm", "rest", "dele"}) {
            commands.put(name, all.get(name));
        }
        StandardCommandManager manager = new StandardCommandManager();
        manager.initialize(commands, themes.toAbsolutePath().toString());

        assertArrayEquals(new String[]{"SIZE"}, feat(manager, "size"));
        assertArrayEquals(new String[]{"MDTM"}, feat(manager, "mdtm"));
        assertArrayEquals(new String[]{"REST STREAM"}, feat(manager, "rest"));
        assertNull(feat(manager, "dele"));
    }

    private static String[] feat(StandardCommandManager manager, String command) {
        return manager.getCommandHandlersMap().get(command).getCommandInterfaceInstance().getFeatReplies();
    }
}
