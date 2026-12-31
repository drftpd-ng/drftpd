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
package org.drftpd.rulescheck.master;

import org.drftpd.common.vfs.CaseInsensitiveTreeMap;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.rulescheck.master.metadata.RulesCheckResult;
import org.drftpd.rulescheck.master.metadata.StageResult;
import org.drftpd.rulescheck.master.rules.ReleaseFiles;
import org.drftpd.zipscript.common.sfv.SFVInfo;
import org.drftpd.zipscript.common.zip.DizInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The packaging stage on a real virtual file system: the settle timer, and what can happen to a release meanwhile.
 */
class PackStageTest {

    private static final String RULES = """
            name=tv
            version=1
            bind.1=/TV/*
            exempt.groups=TRUSTED
            rule.1.id=N
            rule.1.check=name.group
            rule.2.id=P
            rule.2.check=pack.count
            rule.2.glob=*.nfo
            rule.2.min=1
            rule.2.message=NFO is missing
            """;

    private static final String REL = "/TV/Rel-GRP";
    private static final long MINUTE = TimeUnit.MINUTES.toMillis(1);

    @TempDir
    Path dir;

    private TestSite _site;
    private RulesCheckManager _manager;
    private DirectoryHandle _release;
    private FileHandle _rar;

    @BeforeEach
    void setUp() throws Exception {
        _site = new TestSite(dir);
        _manager = new RulesCheckManager(_site.stateFile(), new AutoNuker());
        _site.configure(_manager, RULES);
        _release = TestSite.mkdir(REL);
        _rar = _site.file(REL + "/a.rar", 100);
    }

    @AfterEach
    void tearDown() {
        _site.close();
    }

    private static StageResult pack(String path) throws Exception {
        RulesCheckResult stored = RulesCheckManager.stored(new DirectoryHandle(path));
        return stored == null ? null : stored.getStage(RulesCheckResult.STAGE_PACK);
    }

    /** The timer, this long after the race */
    private void settleAfter(long minutes) {
        _manager.settleDue(System.currentTimeMillis() + minutes * MINUTE);
    }

    @Test
    void provisionalAtTheEndOfTheRaceThenFinal() throws Exception {
        _manager.completed(_release, "bob");
        assertEquals(StageResult.PROVISIONAL, pack(REL).getStatus());
        assertEquals("bob", _manager.getQueue().get(REL).getUsername());

        settleAfter(9);
        assertEquals(StageResult.PROVISIONAL, pack(REL).getStatus());
        settleAfter(11);
        assertEquals(StageResult.FAIL, pack(REL).getStatus());
        assertEquals("P [info] NFO is missing (0 *.nfo, at least 1 expected)",
                pack(REL).getViolations().getFirst().toString());
        assertEquals(0, _manager.getQueue().size());
    }

    @Test
    void theNfoThatCameLastCounts() throws Exception {
        _manager.completed(_release, "bob");
        _site.file(REL + "/a.nfo", 1);
        settleAfter(11);
        assertEquals(StageResult.PASS, pack(REL).getStatus());
    }

    @Test
    void aDiscDirectoryBelongsToItsRelease() throws Exception {
        _manager.completed(TestSite.mkdir(REL + "/CD1"), "bob");
        assertEquals(StageResult.PROVISIONAL, pack(REL).getStatus());
        assertNull(pack(REL + "/CD1"));
    }

    @Test
    void notCheckedWithoutARuleSetOrPackRulesOrForAnExemptGroup() throws Exception {
        _manager.completed(TestSite.mkdir("/X/Rel-GRP"), "bob");
        assertNull(pack("/X/Rel-GRP"));
        _manager.completed(TestSite.mkdir("/TV/Rel-TRUSTED"), "bob");
        assertEquals(StageResult.SKIPPED, pack("/TV/Rel-TRUSTED").getStatus());
        _site.configure(_manager, "name=t\nversion=1\nbind.1=/TV/*\nrule.1.id=N\nrule.1.check=name.group\n");
        _manager.completed(_release, "bob");
        assertNull(RulesCheckManager.stored(_release));
        assertEquals(0, _manager.getQueue().size());
    }

    @Test
    void waitsForASlaveThatIsOfflineThenGivesUpWithoutAFailure() throws Exception {
        _manager.completed(_release, "bob");
        _site.slave.setAvailable(false);
        settleAfter(11);
        assertEquals(StageResult.PROVISIONAL, pack(REL).getStatus());
        assertEquals(1, _manager.getQueue().get(REL).getRetries());

        for (int i = 0; i < RulesCheckManager.MAX_RETRIES; i++) {
            settleAfter(1000L * (i + 1));
        }
        assertEquals(StageResult.UNKNOWN, pack(REL).getStatus());
        assertEquals(List.of("P"), pack(REL).getUnknownRules());
        assertEquals(0, _manager.getQueue().size());
    }

    @Test
    void renamedWhileWaiting() throws Exception {
        _manager.completed(_release, "bob");
        _release.renameToUnchecked(new DirectoryHandle("/TV/New-GRP"));
        // The timer can come before the event of the rename: the entry is kept for one more turn
        settleAfter(11);
        assertEquals(1, _manager.getQueue().size());
        _manager.getQueue().moved(REL, "/TV/New-GRP");
        settleAfter(20);
        assertEquals(StageResult.FAIL, pack("/TV/New-GRP").getStatus());
        assertEquals("New-GRP", pack("/TV/New-GRP").getCheckedName());
        assertEquals(0, _manager.getQueue().size());
    }

    @Test
    void wipedWhileWaiting() throws Exception {
        _manager.completed(_release, "bob");
        TestSite.delete(REL);
        settleAfter(11);
        settleAfter(20);
        assertEquals(0, _manager.getQueue().size());
    }

    @Test
    void wipedAndMadeAgainWhileWaiting() throws Exception {
        _manager.completed(_release, "bob");
        TestSite.delete(REL);
        TestSite.mkdir(REL);
        settleAfter(11);
        assertNull(RulesCheckManager.stored(_release), "the old entry says nothing about the new release");
        assertEquals(0, _manager.getQueue().size());
    }

    @Test
    void nukedWhileWaiting() throws Exception {
        _manager.completed(_release, "bob");
        _release.renameToUnchecked(new DirectoryHandle("/TV/[NUKED]-Rel-GRP"));
        _manager.getQueue().moved(REL, "/TV/[NUKED]-Rel-GRP");
        settleAfter(11);
        assertEquals(StageResult.PROVISIONAL, pack("/TV/[NUKED]-Rel-GRP").getStatus());
        assertEquals(0, _manager.getQueue().size());
    }

    @Test
    void survivesARestart() throws Exception {
        _manager.completed(_release, "bob");
        RulesCheckManager restarted = new RulesCheckManager(_site.stateFile(), new AutoNuker());
        _site.configure(restarted, RULES);
        restarted.getQueue().load();
        assertEquals("bob", restarted.getQueue().get(REL).getUsername());
        restarted.settleDue(System.currentTimeMillis() + 11 * MINUTE);
        assertEquals(StageResult.FAIL, pack(REL).getStatus());

        restarted.getQueue().load();
        assertEquals(0, restarted.getQueue().size(), "saved when done");
    }

    @Test
    void aBrokenStateFileIsIgnored() throws Exception {
        for (String content : List.of("", "{", "[1]", "{\"a\":1}")) {
            Files.writeString(_site.stateFile(), content);
            _manager.getQueue().load();
            assertEquals(0, _manager.getQueue().size(), content);
        }
    }

    @Test
    void queueMax() throws Exception {
        _site.configure(_manager, RULES, "queue.max=1");
        _manager.completed(_release, "bob");
        _manager.completed(TestSite.mkdir("/TV/Two-GRP"), "bob");
        assertNull(pack("/TV/Two-GRP"));
        _manager.completed(_release, "carol");
        assertEquals("carol", _manager.getQueue().get(REL).getUsername());
    }

    @Test
    void theTimerIsNotPartOfTheQueue() throws Exception {
        _site.configure(_manager, RULES, "queue.max=1");
        _manager.checkAllAndStore(_release, "op");
        assertEquals(StageResult.FAIL, pack(REL).getStatus());
        _site.file(REL + "/a.nfo", 1);
        _manager.startTimer();
        try {
            _manager.recheckFiles(_release, "bob");
            for (int i = 0; i < 500 && !StageResult.PASS.equals(pack(REL).getStatus()); i++) {
                Thread.sleep(10);
            }
            assertEquals(StageResult.PASS, pack(REL).getStatus());
        } finally {
            _manager.stopTimer();
        }
    }

    @Test
    void aRenameDoesNotWaitForTheStateFile() throws Exception {
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch written = new CountDownLatch(1);
        List<List<String>> files = new ArrayList<>();
        SettleQueue queue = new SettleQueue(_site.stateFile()) {
            @Override
            void write(List<PendingCheck> checks) {
                files.add(checks.stream().map(PendingCheck::getPath).toList());
                writing.countDown();
                try {
                    assertTrue(written.await(20, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        queue.add(new PendingCheck(REL, 1, "bob", 1), 10);
        Thread saver = new Thread(queue::save);
        saver.start();
        assertTrue(writing.await(20, TimeUnit.SECONDS));
        Thread event = new Thread(() -> queue.moved(REL, "/TV/New-GRP"));
        event.start();
        event.join(5000);
        boolean done = !event.isAlive();
        written.countDown();
        saver.join();
        event.join();
        assertTrue(done, "the event thread waits for the disk");
        queue.save();
        queue.save();
        assertEquals(List.of(List.of(REL), List.of("/TV/New-GRP")), files, "a change during the write is saved too");
    }

    @Test
    void aStateFileThatCannotBeWrittenIsTriedAgain() {
        int[] writes = new int[1];
        SettleQueue queue = new SettleQueue(_site.stateFile()) {
            @Override
            void write(List<PendingCheck> checks) throws IOException {
                if (writes[0]++ == 0) {
                    throw new IOException("test");
                }
            }
        };
        queue.add(new PendingCheck(REL, 1, "bob", 1), 10);
        queue.save();
        queue.save();
        queue.save();
        assertEquals(2, writes[0]);
    }

    /** At a start with a broken rule file nothing is known about the release, which is no reason to forget it */
    @Test
    void aBrokenRuleFileDoesNotRemoveResults() throws Exception {
        _manager.checkAllAndStore(_release, "op");
        RulesCheckManager restarted = new RulesCheckManager(_site.stateFile());
        _site.configure(restarted, "name=tv\nversion 1\n");
        assertNotNull(restarted.getSlots().getFirst().error());
        assertNull(restarted.checkAndStore(_release, "op"));
        assertEquals(List.of("name", "pack"),
                List.copyOf(RulesCheckManager.stored(_release).getStages().keySet()));

        restarted = new RulesCheckManager(_site.stateFile());
        _site.configure(restarted, RULES, "ruleset.1=tv,rules");
        assertNull(restarted.checkAndStore(_release, "op"));
        assertNotNull(RulesCheckManager.stored(_release));

        // One that is loaded and not bound to the release says something about it
        _site.configure(restarted, RULES.replace("/TV/*", "/MP3/*"));
        assertNull(restarted.checkAndStore(_release, "op"));
        assertNull(RulesCheckManager.stored(_release));
    }

    @Test
    void aBrokenRuleFileDoesNotEndTheWait() throws Exception {
        _manager.completed(_release, "bob");
        RulesCheckManager restarted = new RulesCheckManager(_site.stateFile());
        restarted.getQueue().load();
        _site.configure(restarted, "name=tv\nversion 1\n");
        restarted.settleDue(System.currentTimeMillis() + 11 * MINUTE);
        assertEquals(StageResult.PROVISIONAL, pack(REL).getStatus());
        assertEquals(1, restarted.getQueue().size());
        _site.configure(restarted, RULES);
        restarted.settleDue(System.currentTimeMillis() + 30 * MINUTE);
        assertEquals(StageResult.FAIL, pack(REL).getStatus());
    }

    @Test
    void namesHiddenByPrivpathAreNotShown() throws Exception {
        _site.privpath("*/secret.exe =siteop");
        _site.privpath("*/Hidden/ =siteop");
        _site.configure(_manager, """
                name=tv
                version=1
                bind.1=/TV/*
                rule.1.id=F
                rule.1.check=pack.forbidden
                rule.1.globs=*.exe
                rule.2.id=S
                rule.2.check=pack.subdirs
                rule.2.allowed=Sample
                rule.3.id=A
                rule.3.check=pack.archive
                rule.3.glob=*.zip
                rule.3.sizes=5B
                """);
        _site.file(REL + "/open.exe", 1);
        _site.file(REL + "/secret.exe", 1);
        TestSite.mkdir(REL + "/Hidden");
        TestSite.mkdir(REL + "/Hidden/Deeper");
        _site.file(REL + "/Hidden/Deeper/x.exe", 1);
        _site.file(REL + "/Hidden/y.zip", 9);
        StageResult result = _manager.checkAllAndStore(_release, "op").get("pack");
        assertEquals(List.of("F [info] pack.forbidden (found: open.exe, 2 hidden)",
                        "S [info] pack.subdirs (not allowed: 1 hidden)",
                        "A [info] pack.archive (a hidden file has 9 bytes, larger than allowed)"),
                result.getViolations().stream().map(Object::toString).toList());
        assertFalse(RulesCheckManager.isHidden(_release));
        _site.privpath("/TV/* =siteop");
        assertTrue(RulesCheckManager.isHidden(_release));
        assertTrue(RulesCheckManager.isHidden(new DirectoryHandle("/TV/Gone-GRP")), "when in doubt");
    }

    /** A privpath line that lets everyone in, or everyone but some, hides nothing */
    @Test
    void namesOpenToAlmostEveryoneAreShown() throws Exception {
        _site.privpath("*/staff.exe =siteop !*");
        _site.privpath("*/all.exe *");
        _site.privpath("*/most.exe !=leech *");
        _site.privpath("*/Extras/ !=leech *");
        _site.privpath("/TV/* !=leech -bob *");
        _site.configure(_manager, """
                name=tv
                version=1
                bind.1=/TV/*
                rule.1.id=F
                rule.1.check=pack.forbidden
                rule.1.globs=*.exe
                rule.2.id=S
                rule.2.check=pack.subdirs
                rule.2.allowed=Sample
                """);
        for (String name : List.of("all", "most", "staff")) {
            _site.file(REL + "/" + name + ".exe", 1);
        }
        TestSite.mkdir(REL + "/Extras");
        assertFalse(RulesCheckManager.isHidden(_release));
        assertEquals(List.of("F [info] pack.forbidden (found: all.exe, most.exe, 1 hidden)",
                        "S [info] pack.subdirs (not allowed: Extras)"),
                _manager.checkAllAndStore(_release, "op").get("pack").getViolations().stream()
                        .map(Object::toString).toList());
        TestSite.delete(REL);
        assertTrue(RulesCheckManager.isHidden(_release), "when in doubt");
    }

    @Test
    void nothingHappensWhileDisabled() throws Exception {
        _manager.completed(_release, "bob");
        _site.configure(_manager, RULES, "enabled=false");
        settleAfter(11);
        assertEquals(StageResult.PROVISIONAL, pack(REL).getStatus());
        assertEquals(1, _manager.getQueue().size());
    }

    @Test
    void siteRulescheckMakesTheResultFinal() throws Exception {
        _manager.completed(_release, "bob");
        assertEquals(List.of("name", "pack"), List.copyOf(_manager.checkAllAndStore(_release, "op").keySet()));
        assertEquals(StageResult.FAIL, pack(REL).getStatus());
        long time = pack(REL).getTime();
        settleAfter(11);
        assertEquals(time, pack(REL).getTime(), "the timer does not report it again");
        assertEquals(0, _manager.getQueue().size());
    }

    @Test
    void siteRulescheckKeepsTheTimerWhenItCannotTell() throws Exception {
        _manager.completed(_release, "bob");
        _site.slave.setAvailable(false);
        assertEquals(StageResult.UNKNOWN, _manager.checkAllAndStore(_release, "op").get("pack").getStatus());
        assertEquals(StageResult.PROVISIONAL, pack(REL).getStatus());
        _site.slave.setAvailable(true);
        settleAfter(11);
        assertEquals(StageResult.FAIL, pack(REL).getStatus());
    }

    @Test
    void commandReplyHasEveryStage() throws Exception {
        assertEquals(List.of(REL, "Rule set tv, version 1: name pass", "Rule set tv, version 1: pack fail",
                        "P [info] NFO is missing (0 *.nfo, at least 1 expected)"),
                List.copyOf(RulesCheckCommands.report(_manager, REL, _manager.checkAll(_release)).getComment()));
        assertNull(RulesCheckManager.stored(_release));
    }

    @Test
    void readerSeesTheTreeAndIncompleteReleases() throws Exception {
        TestSite.mkdir(REL + "/CD1");
        _site.file(REL + "/CD1/b.rar", 7);
        ReleaseFiles files = ReleaseReader.read(_release).files();
        assertNull(files.uncertain());
        assertEquals(List.of(new ReleaseFiles.Entry("a.rar", 100)), files.root().files());
        assertEquals("CD1", files.root().folders().getFirst().path());
        assertEquals(List.of(new ReleaseFiles.Entry("b.rar", 7)), files.root().folders().getFirst().files());

        CaseInsensitiveTreeMap<String, Long> entries = new CaseInsensitiveTreeMap<>();
        entries.put("A.RAR", 1L);
        SFVInfo sfv = new SFVInfo();
        sfv.setSFVFileName("a.sfv");
        sfv.setEntries(entries);
        _release.addPluginMetaData(SFVInfo.SFVINFO, sfv);
        _site.file(REL + "/a.sfv", 1);
        assertNull(ReleaseReader.read(_release).files().uncertain());
        entries.put("a.r00", 1L);
        assertEquals("the release is not complete", ReleaseReader.read(_release).files().uncertain());

        DirectoryHandle zip = TestSite.mkdir("/TV/Zip-GRP");
        _site.file("/TV/Zip-GRP/1.zip", 1);
        DizInfo diz = new DizInfo();
        diz.setValid(true);
        diz.setTotal(1);
        zip.addPluginMetaData(DizInfo.DIZINFO, diz);
        assertNull(ReleaseReader.read(zip).files().uncertain());
        diz.setTotal(2);
        assertEquals("the release is not complete", ReleaseReader.read(zip).files().uncertain());
    }

    @Test
    void listingEntry() throws Exception {
        _manager.completed(_release, "bob");
        assertEquals("provisional", RulesCheckList.status(RulesCheckManager.stored(_release)));
        _manager.checkAllAndStore(_release, "op");
        RulesCheckResult stored = RulesCheckManager.stored(_release);
        assertEquals(Map.of("ruleset", "tv", "version", "1", "status", "1 info"), RulesCheckList.variables(stored));
        _site.file(REL + "/a.nfo", 1);
        _manager.checkAllAndStore(_release, "op");
        assertEquals("pass", RulesCheckList.status(RulesCheckManager.stored(_release)));
        assertNull(RulesCheckList.variables(new RulesCheckResult()));
    }
}
