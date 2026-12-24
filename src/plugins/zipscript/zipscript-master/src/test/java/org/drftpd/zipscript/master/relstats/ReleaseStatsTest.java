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
package org.drftpd.zipscript.master.relstats;

import org.drftpd.common.dynamicdata.Key;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.zipscript.common.sfv.SFVInfo;
import org.drftpd.zipscript.master.RaceNameMasker;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReleaseStatsTest {

    private static final long T = 1_000_000L;

    private static ReleaseStats.Upload upload(String file, String user, String group, long bytes, long millis,
                                              long end, String slave) {
        return new ReleaseStats.Upload(file, user, group, bytes, millis, end, slave);
    }

    /** A race of two users on two slaves. */
    private static ReleaseStats race() {
        ReleaseStats stats = new ReleaseStats();
        stats.add(upload("a.r00", "alice", "AAA", 4_000_000, 2_000, T + 2_000, "slave1"));
        stats.add(upload("a.r01", "bob", "BBB", 1_000_000, 1_000, T + 2_500, "slave2"));
        stats.add(upload("a.r02", "alice", "AAA", 2_000_000, 500, T + 9_000, "slave2"));
        stats.add(upload("a.nfo", "bob", "BBB", 500, 100, T + 9_500, "slave1"));
        stats.setSfv(Set.of("A.R00", "a.r01", "a.r02"));
        return stats;
    }

    @Test
    void theSummaryMatchesTheTransfers() {
        ReleaseStats.Summary s = race().summary();
        assertEquals(T, s.first());
        assertEquals(T + 9_000, s.last());
        assertEquals(3, s.files());
        assertEquals(7_000_000, s.bytes());
        assertEquals(2_000_000, s.speed());
        assertEquals(4_000_000, s.peak());
        assertEquals(List.of(new ReleaseStats.Position("alice", 2, 6_000_000, 2_400_000),
                new ReleaseStats.Position("bob", 1, 1_000_000, 1_000_000)), s.users());
        assertEquals(List.of("AAA", "BBB"), s.groups().stream().map(ReleaseStats.Position::name).toList());
        assertEquals(List.of("slave1", "slave2"), s.slaves());
    }

    @Test
    void withoutSfvEveryUploadCounts() {
        ReleaseStats stats = race();
        stats.setSfv(null);
        assertEquals(4, stats.summary().files());
    }

    @Test
    void aFileUploadedAgainCountsOnceAndDeletedOnesDoNot() {
        ReleaseStats stats = race();
        stats.add(upload("a.r01", "carol", null, 1_000_000, 1_000, T + 20_000, null));
        assertEquals(3, stats.summary().files());
        assertEquals("carol", stats.summary().users().get(1).name());
        stats.retain(u -> u.file().equals("a.r00"));
        assertEquals(1, stats.summary().files());
        stats.retain(u -> false);
        assertNull(stats.summary());
        assertTrue(stats.isEmpty());
    }

    @Test
    void theStoredTextIsReadBack() {
        assertEquals(race().summary(), ReleaseStats.parse(race().toJson()).summary());
        assertNull(ReleaseStats.parse("{not json"));
        assertNull(ReleaseStats.parse("null"));
    }

    @Test
    void replyOfSiteRelstats() {
        ReleaseStats stats = race();
        List<String> lines = ReleaseStatsCommands.report("Release", stats, stats.summary(),
                new RaceNameMasker(new Properties()), "MP3", ZoneOffset.UTC);
        String text = String.join("\n", lines);
        assertTrue(text.startsWith("Release stats of Release\n3 files, "), text);
        assertTrue(text.contains("\n1. alice/AAA 2 files "), text);
        assertTrue(text.contains("\n2. bob/BBB 1 files "), text);
        assertTrue(text.endsWith("Slaves: slave1, slave2"), text);
    }

    @Test
    void hiddenUsersAreMasked() {
        Properties props = new Properties();
        props.setProperty("hideuser.enabled", "true");
        props.setProperty("hideuser.users", "alice");
        ReleaseStats stats = race();
        String text = String.join("\n", ReleaseStatsCommands.report("Release", stats, stats.summary(),
                new RaceNameMasker(props), "MP3", ZoneOffset.UTC));
        assertTrue(!text.contains("alice") && text.contains("Anonymous"), text);
    }

    @Test
    void theShippedConfigurationLeavesItOff() throws Exception {
        Properties shipped = new Properties();
        try (InputStream in = Files.newInputStream(
                Path.of("src/main/resources/master/config/plugins/zipscript.conf.dist"))) {
            shipped.load(in);
        }
        assertEquals("false", shipped.getProperty("relstats.enabled"));
        // a failed upload is not even looked at
        new ReleaseStatsHook().doRelStatsSTORPostHook(null, new CommandResponse(426, "Transfer aborted"));
    }

    @Test
    void theCaseOfTheSfvDoesNotMatterAlsoAfterStoring() {
        ReleaseStats stats = ReleaseStats.parse(race().toJson());
        assertEquals(3, stats.summary().files());
    }

    @Test
    void deletedAndRenamedFilesAreNotShown() throws Exception {
        FakeDir dir = new FakeDir();
        dir.put("a.r00", 10);
        ReleaseStatsHook.record(dir, upload("a.r00", "alice", "AAA", 10, 1, T, "s"));
        dir.put("a.r01", 20);
        ReleaseStatsHook.record(dir, upload("a.r01", "bob", "BBB", 20, 1, T, "s"));
        dir.files.remove("a.r01");
        dir.put("renamed.r01", 20);
        ReleaseStats loaded = ReleaseStatsHook.load(dir);
        ReleaseStatsHook.refresh(dir, loaded);
        assertEquals(1, loaded.summary().files());
        // another file under the name of a recorded one
        dir.sizes.put("a.r00", 11L);
        ReleaseStatsHook.refresh(dir, loaded);
        assertNull(loaded.summary());
    }

    @Test
    void withoutItsSfvEveryUploadCountsAgain() throws Exception {
        FakeDir dir = new FakeDir();
        dir.put("a.nfo", 5);
        dir.put("a.sfv", 1);
        ReleaseStats stats = new ReleaseStats();
        stats.add(upload("a.nfo", "bob", "BBB", 5, 1, T, "s"));
        stats.setSfv(Set.of("a.r00"));
        assertNull(stats.summary());
        ReleaseStatsHook.refresh(dir, stats);
        assertNull(stats.summary(), "an .sfv which is not read yet keeps what is known");
        dir.files.remove("a.sfv");
        ReleaseStatsHook.refresh(dir, stats);
        assertEquals(1, stats.summary().files());
    }

    @Test
    void uploadsOverTheLimitAreShown() {
        ReleaseStats stats = new ReleaseStats();
        for (int i = 0; i <= ReleaseStats.MAX_UPLOADS; i++) {
            stats.add(upload("f" + i, "alice", "AAA", 1, 1, T, "s"));
        }
        assertEquals(1, stats.getDropped());
        List<String> lines = ReleaseStatsCommands.report("Release", stats, stats.summary(),
                new RaceNameMasker(new Properties()), "MP3", ZoneOffset.UTC);
        assertTrue(lines.get(lines.size() - 1).startsWith("Not counted: 1 uploads"), lines.toString());
    }

    @Test
    void theSameFileOverTheLimitIsCountedOnce() {
        ReleaseStats stats = new ReleaseStats();
        for (int i = 0; i <= ReleaseStats.MAX_UPLOADS; i++) {
            stats.add(upload("f" + i, "alice", "AAA", 1, 1, T, "s"));
        }
        stats.add(upload("f" + ReleaseStats.MAX_UPLOADS, "alice", "AAA", 1, 1, T + 1, "s"));
        assertEquals(1, stats.getDropped());
    }

    @Test
    void aDeletedFileMakesRoomBeforeTheNextOneIsAdded() throws Exception {
        FakeDir dir = new FakeDir();
        ReleaseStats full = new ReleaseStats();
        for (int i = 0; i < ReleaseStats.MAX_UPLOADS; i++) {
            dir.put("f" + i, 1);
            full.add(upload("f" + i, "alice", "AAA", 1, 1, T, "s"));
        }
        dir.addUntypedPluginMetaData(ReleaseStats.KEY, full.toJson());
        dir.files.remove("f0");
        dir.put("new", 1);

        ReleaseStatsHook.record(dir, upload("new", "bob", "BBB", 1, 1, T, "s"));

        ReleaseStats loaded = ReleaseStatsHook.load(dir);
        assertEquals(0, loaded.getDropped());
        assertEquals(ReleaseStats.MAX_UPLOADS, loaded.summary().files());
        assertTrue(loaded.summary().users().stream().anyMatch(u -> u.name().equals("bob")));
    }

    @Test
    void theGroupLineDoesNotGiveAwayAHiddenUser() {
        Properties props = new Properties();
        props.setProperty("hideuser.enabled", "true");
        props.setProperty("hideuser.users", "alice");
        ReleaseStats stats = race();
        String text = String.join("\n", ReleaseStatsCommands.report("Release", stats, stats.summary(),
                new RaceNameMasker(props), "MP3", ZoneOffset.UTC));
        assertTrue(!text.contains("AAA") && text.contains("BBB"), text);
    }

    /** A directory which keeps its plugin data in memory. */
    private static class FakeDir extends DirectoryHandle {
        final Map<String, Object> untyped = new HashMap<>();
        final Set<String> files = new TreeSet<>();
        final Map<String, Long> sizes = new HashMap<>();

        void put(String name, long size) {
            files.add(name);
            sizes.put(name, size);
        }

        @Override
        public String getPath() {
            return "/release";
        }
        SFVInfo sfv;

        FakeDir() {
            super("/release");
        }

        @Override
        public Set<FileHandle> getFilesUnchecked() {
            Set<FileHandle> handles = new java.util.HashSet<>();
            files.forEach(name -> handles.add(new FileHandle("/release/" + name) {
                @Override
                public long getSize() {
                    return sizes.getOrDefault(name, 0L);
                }
            }));
            return handles;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T getPluginMetaData(Key<T> key) throws KeyNotFoundException {
            if (sfv == null) {
                throw new KeyNotFoundException();
            }
            return (T) sfv;
        }

        @Override
        public <T> void addUntypedPluginMetaData(String key, T object) {
            untyped.put(key, object);
        }

        @Override
        public <T> T getUntypedPluginMetaData(String key, Class<T> clazz) {
            return clazz.cast(untyped.get(key));
        }
    }

    @Test
    void theRecordFollowsTheDirectory() throws Exception {
        FakeDir dir = new FakeDir();
        assertNull(ReleaseStatsHook.load(dir));
        dir.put("a.r00", 10);
        ReleaseStatsHook.record(dir, upload("a.r00", "alice", "AAA", 10, 1, T, "s"));
        dir.put("a.r01", 20);
        ReleaseStatsHook.record(dir, upload("a.r01", "bob", "BBB", 20, 1, T, "s"));
        assertEquals(2, ReleaseStatsHook.load(dir).summary().files());
        // a bad file which the zipscript has deleted again
        dir.files.remove("a.r01");
        ReleaseStatsHook.record(dir, null);
        assertEquals(1, ReleaseStatsHook.load(dir).summary().files());
    }
}
