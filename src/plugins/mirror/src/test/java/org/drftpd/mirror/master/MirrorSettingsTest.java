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
package org.drftpd.mirror.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public class MirrorSettingsTest {

    private static Properties props(String... kv) {
        Properties p = new Properties();
        for (int i = 0; i < kv.length; i += 2) {
            p.setProperty(kv[i], kv[i + 1]);
        }
        return p;
    }

    private static MirrorSettings load(Properties p) {
        return new MirrorSettings(p, name -> true);
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void validEntriesAreRead() {
        MirrorSettings s = load(props(
                "pre.unmirror.time", "30",
                "1.nbrOfMirrors", "2",
                "1.priority", "5",
                "1.path1", "/A/.*",
                "1.path2", "/B/.*",
                "1.excludePath1", ".*/sample/.*",
                "1.slaves", "S1 S2",
                "1.unmirrorExclude", ".*nfo",
                "2.nbrOfMirrors", "3",
                "2.path1", "/C/.*",
                "2.excludeSlaves", "S9"));
        assertEquals(30L * 60000L, s.getUnmirrorTime());
        assertEquals(2, s.getConfigurations().size());
        MirrorSettings.MirrorConfiguration c1 = s.getConfigurations().get(0);
        assertEquals(2, c1.getNbrOfMirrors());
        assertEquals(5, c1.getPriority());
        assertEquals(List.of("/A/.*", "/B/.*"), c1.getPaths());
        assertEquals(List.of(".*/sample/.*"), c1.getExcludedPaths());
        assertEquals(List.of("S1", "S2"), c1.getSlaves());
        MirrorSettings.MirrorConfiguration c2 = s.getConfigurations().get(1);
        assertEquals(3, c2.getNbrOfMirrors());
        assertEquals(3, c2.getPriority(), "priority defaults to 3");
        assertEquals(List.of("S9"), c2.getExcludedSlaves());
        assertEquals(List.of(".*nfo"), s.getUnmirrorExcludePaths());
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void badNbrOfMirrorsIsSkippedAndTheNextEntryStillLoads() {
        MirrorSettings s = load(props(
                "1.nbrOfMirrors", "abc", "1.path1", "/A/.*",
                "2.nbrOfMirrors", "1", "2.path1", "/B/.*",
                "3.nbrOfMirrors", "2", "3.path1", "/C/.*"));
        assertEquals(1, s.getConfigurations().size());
        assertEquals(List.of("/C/.*"), s.getConfigurations().get(0).getPaths());
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void badPriorityIsSkippedAndTheNextEntryStillLoads() {
        MirrorSettings s = load(props(
                "1.nbrOfMirrors", "2", "1.priority", "high", "1.path1", "/A/.*",
                "2.nbrOfMirrors", "2", "2.priority", "0", "2.path1", "/B/.*",
                "3.nbrOfMirrors", "2", "3.priority", "1", "3.path1", "/C/.*"));
        assertEquals(1, s.getConfigurations().size());
        assertEquals(1, s.getConfigurations().get(0).getPriority());
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void missingValuesUseDefaultsAndReadingStopsAtTheFirstGap() {
        MirrorSettings s = load(props(
                "1.nbrOfMirrors", "2", "1.path1", "/A/.*",
                "3.nbrOfMirrors", "2", "3.path1", "/C/.*"));
        assertEquals(60L * 60000L, s.getUnmirrorTime());
        assertEquals(1, s.getConfigurations().size());
        assertTrue(s.getConfigurations().get(0).getSlaves().isEmpty());
        assertTrue(s.getUnmirrorExcludePaths().isEmpty());
        assertTrue(load(props()).getConfigurations().isEmpty());
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void badUnmirrorTimeFallsBackToTheDefault() {
        assertEquals(60L * 60000L, load(props("pre.unmirror.time", "soon")).getUnmirrorTime());
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void reloadReplacesThePreviousConfiguration() {
        MirrorSettings s = load(props("1.nbrOfMirrors", "2", "1.path1", "/A/.*"));
        s.reload(props("1.nbrOfMirrors", "x"), name -> true);
        assertTrue(s.getConfigurations().isEmpty());
    }

    /** Runs the loader and returns the WARN messages it logged. */
    private static List<String> warnings(Properties p) {
        List<String> msgs = new ArrayList<>();
        AbstractAppender app = new AbstractAppender("mirrorTest", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent e) {
                if (e.getLevel() == org.apache.logging.log4j.Level.WARN) {
                    msgs.add(e.getMessage().getFormattedMessage());
                }
            }
        };
        app.start();
        LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
        org.apache.logging.log4j.core.Logger l = ctx.getLogger(MirrorSettings.class.getName());
        l.addAppender(app);
        try {
            load(p);
        } finally {
            l.removeAppender(app);
            app.stop();
        }
        return msgs;
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void entryWithoutPathsWarnsButIsKept() {
        Properties p = props("1.nbrOfMirrors", "2");
        assertEquals(1, load(p).getConfigurations().size(), "entry is kept as before");
        List<String> w = warnings(p);
        assertEquals(1, w.size());
        assertTrue(w.get(0).contains("Entry 1") && w.get(0).contains("1.path1"), w.get(0));
        assertFalse(w.get(0).contains("old style"), w.get(0));
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void oldStylePathKeysAreCalledOut() {
        Properties p = props("1.nbrOfMirrors", "2", "1.path.1", "/A/.*", "1.excludePath.1", "/B/.*");
        MirrorSettings s = load(p);
        assertTrue(s.getConfigurations().get(0).getPaths().isEmpty(), "old style keys are still not read");
        List<String> w = warnings(p);
        assertEquals(1, w.size());
        assertTrue(w.get(0).contains("old style 1.path.N") || w.get(0).contains("old style"), w.get(0));
        assertTrue(w.get(0).contains("1.path1"), w.get(0));
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void validEntryLogsNoWarning() {
        assertTrue(warnings(props("1.nbrOfMirrors", "2", "1.path1", "/A/.*")).isEmpty());
    }

    // Characterization: results the old code already produced for accepted input, must not change.
    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void acceptedInputKeepsItsOldResult() {
        MirrorSettings s = load(props(
                "pre.unmirror.time", "0",
                "1.nbrOfMirrors", "2",
                "1.path1", "/A/.*", "1.path3", "/never/read/after/gap",
                "1.excludePath1", "/x", "1.excludePath3", "/never",
                "1.slaves", "S1  S2",
                "1.excludeSlaves", "S9",
                "1.unmirrorExclude", "u1",
                "2.nbrOfMirrors", "5", "2.priority", "1", "2.path1", "/B/.*",
                "2.unmirrorExclude", "u2"));
        assertEquals(0L, s.getUnmirrorTime());
        assertEquals(2, s.getConfigurations().size());
        MirrorSettings.MirrorConfiguration c = s.getConfigurations().get(0);
        assertEquals(List.of("/A/.*"), c.getPaths(), "numbering stops at the first gap");
        assertEquals(List.of("/x"), c.getExcludedPaths());
        // "\s" splits on a single whitespace: two spaces give an empty name, as before
        assertEquals(List.of("S1", "", "S2"), c.getSlaves());
        assertEquals(List.of("S9"), c.getExcludedSlaves());
        assertEquals(5, s.getConfigurations().get(1).getNbrOfMirrors());
        assertEquals(1, s.getConfigurations().get(1).getPriority());
        assertEquals(List.of("u1", "u2"), s.getUnmirrorExcludePaths());
        // unknown slave names are only logged, the entry keeps them
        assertEquals(List.of("S1", "", "S2"),
                new MirrorSettings(props("1.nbrOfMirrors", "2", "1.path1", "/a", "1.slaves", "S1  S2"), n -> false)
                        .getConfigurations().get(0).getSlaves());
    }
}
