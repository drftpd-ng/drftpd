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
package org.drftpd.srr.master;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

public class SrrConfigTest {

    private static Properties props(String... kv) {
        Properties p = new Properties();
        for (int i = 0; i < kv.length; i += 2) {
            p.setProperty(kv[i], kv[i + 1]);
        }
        return p;
    }

    @Test
    public void defaults() {
        SrrConfig c = SrrConfig.parse(new Properties());
        assertTrue(c.getSections().isEmpty());
        assertEquals(Path.of("srr"), c.getSrrDir());
        assertEquals(30, c.getDelaySeconds());
        assertEquals(512 * 1024, c.getStoredMaxBytes());
        assertEquals(300, c.getRetryDelaySeconds());
        assertEquals(12, c.getRetryMax());
        assertTrue(c.isStored("Rel-GRP.nfo"));
        assertTrue(c.isStored("rel.SFV"));
        assertTrue(c.isStored("cover.jpg"));
        assertFalse(c.isStored("rel.r00"));
        assertFalse(c.isStored("rel.mkv"));
        assertFalse(c.isSamples());
        assertEquals(200L * 1024 * 1024, c.getSamplesMaxBytes());
    }

    @Test
    public void sectionsAreNumberedAndCaseInsensitive() {
        SrrConfig c = SrrConfig.parse(props("section.1", "MOVIES-X264", "section.2", " tv ", "section.4", "skipped"));
        assertEquals(Set.of("movies-x264", "tv"), c.getSections());
        assertTrue(c.isAutoSection("movies-X264"));
        assertTrue(c.isAutoSection("TV"));
        assertFalse(c.isAutoSection("skipped"));
        assertFalse(c.isAutoSection(null));
    }

    @Test
    public void sfvIsAlwaysStored() {
        SrrConfig c = SrrConfig.parse(props("stored.include", "(?i).*\\.nfo$"));
        assertTrue(c.isStored("x.sfv"));
        assertTrue(c.isStored("x.NFO"));
        assertFalse(c.isStored("x.jpg"));
    }

    @Test
    public void values() {
        SrrConfig c = SrrConfig.parse(props("srr.dir", "/data/srr", "build.delay.seconds", "0",
                "stored.max_kb", "8192", "retry.delay.seconds", "60", "retry.max", "0",
                "samples.enabled", " True ", "samples.max_mb", "512"));
        assertTrue(c.isSamples());
        assertEquals(512L * 1024 * 1024, c.getSamplesMaxBytes());
        assertEquals(Path.of("/data/srr"), c.getSrrDir());
        assertEquals(0, c.getDelaySeconds());
        assertEquals(8192 * 1024, c.getStoredMaxBytes());
        assertEquals(60, c.getRetryDelaySeconds());
        assertEquals(0, c.getRetryMax());
    }

    @Test
    public void invalidValuesFailClosed() {
        String[][] bad = {
                {"stored.max_kb", "8193"}, {"stored.max_kb", "0"}, {"stored.max_kb", "abc"},
                {"build.delay.seconds", "-1"}, {"retry.delay.seconds", "1"}, {"retry.max", "-2"},
                {"stored.include", "(unclosed"}, {"srr.dir", " "}, {"section.1", " "},
                {"samples.enabled", "yes"}, {"samples.enabled", ""}, {"samples.max_mb", "513"}, {"samples.max_mb", "0"}};
        for (String[] kv : bad) {
            assertThrows(IllegalArgumentException.class, () -> SrrConfig.parse(props(kv[0], kv[1])), kv[0] + "=" + kv[1]);
        }
    }
}
