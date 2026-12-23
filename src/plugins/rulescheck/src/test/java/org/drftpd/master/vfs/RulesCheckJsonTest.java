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
package org.drftpd.master.vfs;

import org.drftpd.master.io.JsonData;
import org.drftpd.rulescheck.master.metadata.RuleViolation;
import org.drftpd.rulescheck.master.metadata.RulesCheckResult;
import org.drftpd.rulescheck.master.metadata.StageResult;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The stored result in the json of a directory, also when the plugin was removed since.
 */
class RulesCheckJsonTest {

    private static String write(Object o) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        JsonData.write(out, o);
        return out.toString(StandardCharsets.UTF_8);
    }

    private static VirtualFileSystemDirectory read(String json) {
        return JsonData.read(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)),
                VirtualFileSystemDirectory.class);
    }

    private static VirtualFileSystemDirectory directory() {
        VirtualFileSystemDirectory dir = new VirtualFileSystemDirectory("user", "group");
        RulesCheckResult result = new RulesCheckResult().withStage(RulesCheckResult.STAGE_NAME,
                new StageResult("tv", "2026-1", "Rel-GRP", 1234567890123L, StageResult.FAIL,
                        List.of(new RuleViolation("N1", "warn", "Message", "detail")), List.of("N2")));
        dir.getPluginMap().setObject(RulesCheckResult.RULESCHECK, result);
        return dir;
    }

    @Test
    void roundTrip() throws Exception {
        RulesCheckResult result = read(write(directory())).getPluginMetaData(RulesCheckResult.RULESCHECK);
        StageResult stage = result.getStage(RulesCheckResult.STAGE_NAME);
        assertEquals("tv", stage.getRuleSet());
        assertEquals("2026-1", stage.getVersion());
        assertEquals("Rel-GRP", stage.getCheckedName());
        assertEquals(1234567890123L, stage.getTime());
        assertEquals(StageResult.FAIL, stage.getStatus());
        assertEquals("N1 [warn] Message (detail)", stage.getViolations().getFirst().toString());
        assertEquals(List.of("N2"), stage.getUnknownRules());
        assertNull(result.getStage("pack"));
    }

    @Test
    void directoryStillLoadsWithoutThePlugin() throws Exception {
        String json = write(directory()).replace("org.drftpd.rulescheck.", "org.drftpd.removedplugin.");
        assertTrue(json.contains("org.drftpd.removedplugin.master.metadata.RulesCheckResult"));
        VirtualFileSystemDirectory dir = read(json);
        assertEquals("user", dir.getUsername());
        assertEquals(1, dir.getPluginMap().size());
        assertInstanceOf(Map.class, dir.getPluginMap().values().iterator().next());
        // and can be written and read again
        assertEquals("group", read(write(dir)).getGroup());
    }
}
