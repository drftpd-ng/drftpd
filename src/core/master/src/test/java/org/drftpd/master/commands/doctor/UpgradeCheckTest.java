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
package org.drftpd.master.commands.doctor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The lines of SITE DOCTOR about the configuration files of the site. */
public class UpgradeCheckTest {

    @TempDir
    Path _config;

    private static List<String> lines(List<CheckResult> results) {
        return results.stream().map(CheckResult::toLine).toList();
    }

    @Test
    public void nothingMissing() throws IOException {
        Files.writeString(_config.resolve("master.conf.dist"), "a=1");
        List<String> ok = List.of("OK   upgrade: your configuration files miss nothing of this version");
        assertEquals(ok, lines(UpgradeCheck.run(_config)));
        assertEquals(ok, lines(UpgradeCheck.summary(_config)));
    }

    @Test
    public void theNotesAreOnlyInTheFullList() throws IOException {
        Files.writeString(_config.resolve("master.conf.dist"), "a=1\nb=2\n#c=3\n");
        Files.writeString(_config.resolve("master.conf"), "a=1");
        assertEquals(List.of("WARN upgrade: master.conf: not set, master.conf.dist has: b=2",
                "OK   upgrade: master.conf: optional settings you don't have: c"), lines(UpgradeCheck.run(_config)));
        assertEquals(List.of("WARN upgrade: 1 to look at in your own configuration files, see SITE DOCTOR upgrade"),
                lines(UpgradeCheck.summary(_config)));
        Files.writeString(_config.resolve("master.conf"), "a=\\users");
        assertEquals(CheckResult.Level.FAIL, UpgradeCheck.summary(_config).get(0).level());
    }

    @Test
    public void aLongListIsCut() {
        String line = UpgradeCheck.items(Collections.nCopies(100, "some.setting=value"));
        assertTrue(line.length() < 320, line);
        assertTrue(line.endsWith(" more, drftpd-config-check shows all"), line);
    }
}
