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
package org.drftpd.traffic.master;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KickHistoryTest {

    @TempDir
    Path dir;

    private static KickHistory.Entry entry(String user, long time) {
        return new KickHistory.Entry(user, "/MP3/Release", "01.mp3", 1024, 2048, "kick", time);
    }

    private KickHistory open(int size) {
        KickHistory history = new KickHistory(file());
        history.setSize(size);
        return history;
    }

    private File file() {
        return dir.resolve("userdata/slowkicks.json").toFile();
    }

    @Test
    void offByDefaultAndWritesNothing() {
        KickHistory history = new KickHistory(file());
        history.add(entry("a", 1));
        assertFalse(history.isEnabled());
        assertFalse(file().exists());
        assertEquals(0, KickHistory.parseSize(null));
    }

    @Test
    void survivesARestartAndKeepsTheNewest() {
        KickHistory history = open(2);
        history.add(entry("a", 1));
        history.add(entry("b", 2));
        history.add(entry("a", 3));

        KickHistory reopened = open(2);
        assertEquals(List.of(3L, 2L), reopened.latest(null, 10).stream().map(KickHistory.Entry::time).toList());
        assertEquals(List.of(entry("a", 3)), reopened.latest("a", 10));
        assertEquals(1, reopened.latest(null, 1).size());
    }

    @Test
    void anUnreadableFileIsKeptAside() throws Exception {
        Files.createDirectories(file().toPath().getParent());
        Files.writeString(file().toPath(), "{not json");
        KickHistory history = open(5);
        history.add(entry("a", 1));
        assertEquals("{not json", Files.readString(dir.resolve("userdata/slowkicks.json.bad")));
        assertEquals(1, open(5).latest(null, 10).size());
    }

    @Test
    void badSizesKeepNoHistory() {
        for (String bad : new String[]{"-1", "10001", "lots"}) {
            assertEquals(0, KickHistory.parseSize(bad), bad);
        }
        assertEquals(100, KickHistory.parseSize(" 100 "));
    }

    @Test
    void replyOfSiteSlowkicks() {
        assertTrue(TrafficCommands.report(new KickHistory(file()), null).getComment().toString()
                .contains("history.size"));
        KickHistory history = open(5);
        assertTrue(TrafficCommands.report(history, "nobody").getComment().toString().contains("No entry for nobody"));
        String line = TrafficCommands.line(entry("a", 0), ZoneOffset.UTC);
        assertTrue(line.startsWith("1970-01-01 00:00:00 kick a "), line);
        assertTrue(line.endsWith("/MP3/Release/01.mp3"), line);
        assertTrue(line.contains("(min "), line);
    }
}
