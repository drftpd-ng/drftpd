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

import org.drftpd.autonuke.master.AutoNukeSettings;
import org.drftpd.autonuke.master.Config;
import org.drftpd.autonuke.master.ConfigData;
import org.drftpd.autonuke.master.DirsToCheck;
import org.drftpd.autonuke.master.DirsToNuke;
import org.drftpd.autonuke.master.EmptyConfig;
import org.drftpd.autonuke.master.MissingConfig;
import org.drftpd.autonuke.master.NukeItem;
import org.drftpd.autonuke.master.NukeTask;
import org.drftpd.autonuke.master.ScanTask;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.approve.metadata.Approve;
import org.drftpd.master.commands.dir.Dir;
import org.drftpd.master.network.Session;
import org.drftpd.master.util.ReplacerUtils;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.mediainfo.common.MediaInfo;
import org.drftpd.rulescheck.master.metadata.RulesCheckResult;
import org.drftpd.rulescheck.master.metadata.StageResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * From a broken rule to the nuke, with the real queues and tasks of autonuke. Only the nuke itself is recorded instead of
 * done.
 */
class EnforcementTest {

    private static final String RULES = """
            name=tv
            version=1
            bind.1=/TV/*
            anchor=none
            rule.1.id=N
            rule.1.check=name.group
            rule.1.action=nuke
            rule.1.message=No group
            rule.2.id=P
            rule.2.check=pack.count
            rule.2.glob=*.nfo
            rule.2.min=1
            rule.2.action=nuke
            rule.2.message=NFO is missing
            rule.3.id=M
            rule.3.check=media.codec
            rule.3.map=H264:AVC
            rule.3.action=nuke
            rule.3.message=Wrong codec
            """;

    private static final String BAD = "/TV/Bad";
    private static final String REL = "/TV/Rel.H264-GRP";
    private static final String NO_GROUP = "rules tv/1 N: No group";
    private static final String NO_NFO = "rules tv/1 P: NFO is missing";

    @TempDir
    Path dir;

    private TestSite _site;
    private RulesCheckManager _manager;
    private final List<String> _nuked = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        _site = new TestSite(dir);
        _manager = newManager(RULES, "actions.max=nuke");
        _site.autonuke("type=RulesCheck");
        DirsToCheck.getDirsToCheck().clear();
        DirsToCheck.getDirsToCheck().getHandedOver().clear();
        DirsToNuke.getDirsToNuke().clear();
        AutoNukeSettings.getSettings().setDebug(false);
    }

    @AfterEach
    void tearDown() {
        AutoNukeSettings.getSettings().setDebug(true);
        AutoNukeSettings.getSettings().setExcludedDirs("");
        DirsToCheck.getDirsToCheck().clear();
        DirsToCheck.getDirsToCheck().getHandedOver().clear();
        DirsToNuke.getDirsToNuke().clear();
        _site.close();
    }

    private RulesCheckManager newManager(String rules, String... config) throws Exception {
        RulesCheckManager manager = new RulesCheckManager(_site.stateFile(), new AutoNuker());
        _site.configure(manager, rules, config);
        _site.plugins.removeIf(p -> p instanceof RulesCheckManager);
        _site.plugins.add(manager);
        return manager;
    }

    /** A directory that was last changed an hour ago, as autonuke has no delay in this test */
    private DirectoryHandle release(String path) throws Exception {
        DirectoryHandle release = TestSite.mkdir(path);
        age(release);
        return release;
    }

    private static void age(DirectoryHandle dir) throws Exception {
        dir.setLastModified(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1));
    }

    private static Collection<DirsToCheck.HandOver> handedOver() {
        assertTrue(DirsToCheck.getDirsToCheck().empty(), "the queue of the other types is not used");
        return DirsToCheck.getDirsToCheck().getHandedOver();
    }

    private void scan() {
        new ScanTask().run();
    }

    private void nuke() {
        new NukeTask() {
            @Override
            public void doNuke(DirectoryHandle dir, int multiplier, String reason) {
                _nuked.add(multiplier + "x " + dir.getPath() + " " + reason);
            }
        }.run();
    }

    private List<String> scanAndNuke() {
        scan();
        nuke();
        return List.copyOf(_nuked);
    }

    private static StageResult stage(DirectoryHandle dir, String stage) throws Exception {
        return RulesCheckManager.stored(dir).getStage(stage);
    }

    /** The first violation as text, with why it is weaker than the rule says */
    private static String violation(StageResult result) {
        return result.getViolations().getFirst().getAction() + " " + result.getViolations().getFirst().getLimit();
    }

    @Test
    void aBadNameIsNukedWithTheRuleAsReason() throws Exception {
        assertEquals("nuke null", violation(_manager.checkAndStore(release(BAD), "bob")));
        assertEquals(List.of("1x " + BAD + " " + NO_GROUP), scanAndNuke());
        assertTrue(handedOver().isEmpty() && DirsToNuke.getDirsToNuke().empty());
    }

    @Test
    void aGoodNameIsNot() throws Exception {
        DirectoryHandle release = release(REL);
        _manager.checkAndStore(release, "bob");
        assertTrue(handedOver().isEmpty());
        DirsToCheck.getDirsToCheck().handOver(release, RulesCheckConfig.class);
        assertEquals(List.of(), scanAndNuke());
    }

    @Test
    void theDefaultCeilingNeverNukes() throws Exception {
        _manager = newManager(RULES);
        DirectoryHandle release = release(BAD);
        assertEquals("warn actions.max=warn", violation(_manager.checkAndStore(release, "bob")));
        assertTrue(handedOver().isEmpty());
        DirsToCheck.getDirsToCheck().handOver(release, RulesCheckConfig.class);
        assertEquals(List.of(), scanAndNuke());
    }

    @Test
    void theCeilingLoweredBeforeTheNuke() throws Exception {
        _manager.checkAndStore(release(BAD), "bob");
        scan();
        _site.configure(_manager, RULES, "actions.max=warn");
        nuke();
        assertEquals(List.of(), _nuked);
    }

    @Test
    void theRuleNoLongerNukes() throws Exception {
        _manager.checkAndStore(release(BAD), "bob");
        _site.configure(_manager, RULES.replace("rule.1.action=nuke", "rule.1.action=warn"), "actions.max=nuke");
        assertEquals(List.of(), scanAndNuke());
    }

    @Test
    void anotherVersionOfTheRulesNeedsANewCheck() throws Exception {
        DirectoryHandle release = release(BAD);
        _manager.checkAndStore(release, "bob");
        _site.configure(_manager, RULES.replace("version=1", "version=2"), "actions.max=nuke");
        assertEquals(List.of(), scanAndNuke());
        _manager.checkAndStore(release, "bob");
        assertEquals(1, scanAndNuke().size());
    }

    @Test
    void aRejectedRuleFileStopsEveryNuke() throws Exception {
        DirectoryHandle release = release(BAD);
        _manager.checkAndStore(release, "bob");
        scan();
        _site.configure(_manager, RULES + "typo=1\n", "actions.max=nuke");
        nuke();
        assertEquals(List.of(), _nuked);
        assertEquals("warn a rule file was rejected, see SITE RULESET -status",
                violation(_manager.checkAndStore(release, "bob")));
    }

    @Test
    void theNameWasFixedInTime() throws Exception {
        DirectoryHandle release = release(BAD);
        _manager.checkAndStore(release, "bob");
        scan();
        DirectoryHandle fixed = new DirectoryHandle("/TV/Good-GRP");
        release.renameToUnchecked(fixed);
        CommandResponse response = rename(fixed);
        assertEquals(List.of(), List.copyOf(response.getComment()));
        assertEquals(StageResult.PASS, stage(fixed, "name").getStatus());
        nuke();
        assertEquals(List.of(), scanAndNuke());
    }

    @Test
    void anotherBadNameDoesNotHelp() throws Exception {
        DirectoryHandle release = release(BAD);
        _manager.checkAndStore(release, "bob");
        scan();
        DirectoryHandle other = new DirectoryHandle("/TV/Worse");
        release.renameToUnchecked(other);
        assertNull(_manager.nukeReason(other), "the result is for the old name");
        CommandResponse response = rename(other);
        assertEquals(List.of("Rules tv/1 N [nuke] No group (no -GROUP at the end)"),
                List.copyOf(response.getComment()));
        nuke();
        age(other);
        assertEquals(List.of("1x /TV/Worse " + NO_GROUP), scanAndNuke());
    }

    private CommandResponse rename(DirectoryHandle to) {
        Session session = new Session() {
            @Override
            public boolean isSecure() {
                return true;
            }

            @Override
            public void printOutput(Object o) {
                // no output expected
            }

            @Override
            public void printOutput(int code, Object o) {
                // no output expected
            }
        };
        session.setObject(Dir.RENAMETO, to);
        CommandRequest request = new CommandRequest("RNTO", to.getPath(), new DirectoryHandle("/TV"), "bob", session,
                new Properties());
        CommandResponse response = new CommandResponse(250, "ok");
        new RulesCheckHooks().doRNTOPostHook(request, response);
        return response;
    }

    @Test
    void aFailedOrUnrelatedRenameIsIgnored() throws Exception {
        TestSite.mkdir(REL);
        TestSite.mkdir(REL + "/CD1");
        rename(new DirectoryHandle(REL + "/CD1"));
        rename(new DirectoryHandle("/TV/None"));
        rename(new DirectoryHandle(_site.file(REL + "/a.nfo", 1).getPath()));
        assertNull(RulesCheckManager.stored(new DirectoryHandle(REL + "/CD1")));
        assertNull(RulesCheckManager.stored(new DirectoryHandle(REL)));
    }

    /** The same packaging result as before the rename must be queued again, autonuke has lost the old path */
    @Test
    void aRenameDoesNotSaveBadPackaging() throws Exception {
        DirectoryHandle release = release(REL);
        _manager.checkAllAndStore(release, "op");
        scan();
        DirectoryHandle other = new DirectoryHandle("/TV/Other.H264-GRP");
        release.renameToUnchecked(other);
        nuke();
        assertEquals(List.of(), _nuked);
        _manager.checkAndStore(other, "bob");
        _manager.recheckMoved(other, "bob");
        age(other);
        assertEquals(List.of("1x " + other.getPath() + " " + NO_NFO), scanAndNuke());
    }

    @Test
    void approved() throws Exception {
        DirectoryHandle release = release(BAD);
        _manager.checkAndStore(release, "bob");
        scan();
        release.addPluginMetaData(Approve.APPROVE, true);
        assertNull(_manager.nukeReason(release));
        nuke();
        assertEquals(List.of(), _nuked);
    }

    @Test
    void exemptUserIsOnlyReported() throws Exception {
        _site.exempt.add(TestSite.USER);
        DirectoryHandle release = release(BAD);
        assertEquals("warn rulescheckexempt in perms.conf", violation(_manager.checkAndStore(release, "bob")));
        assertEquals(StageResult.FAIL, stage(release, "name").getStatus());
        assertTrue(handedOver().isEmpty());

        _site.exempt.clear();
        _manager.checkAndStore(release, "bob");
        scan();
        _site.exempt.add(TestSite.USER);
        nuke();
        assertEquals(List.of(), _nuked, "made exempt before the nuke");
    }

    @Test
    void anUnknownOwnerIsNotNuked() throws Exception {
        _site.usersKnown = false;
        assertEquals("warn the user who made it cannot be looked up",
                violation(_manager.checkAndStore(release(BAD), "bob")));
    }

    @Test
    void autonukeCannotNuke() throws Exception {
        DirectoryHandle release = release(BAD);
        _site.autonuke("type=RulesCheck", "section=X");
        assertEquals("warn autonuke.conf has no RulesCheck type for this section",
                violation(_manager.checkAndStore(release, "bob")));
        _site.autonuke("type=RulesCheck");
        AutoNukeSettings.getSettings().setExcludedDirs("Bad");
        assertEquals("warn autonuke.conf excludes this directory", violation(_manager.checkAndStore(release, "bob")));
        AutoNukeSettings.getSettings().setExcludedDirs("");
        _site.plugins.removeIf(p -> !(p instanceof RulesCheckManager));
        assertEquals("warn the autonuke plugin is not loaded", violation(_manager.checkAndStore(release, "bob")));
        assertTrue(handedOver().isEmpty());
    }

    @Test
    void theTypeKeepsToItsSections() throws Exception {
        DirectoryHandle release = release(BAD);
        _manager.checkAndStore(release, "bob");
        scan();
        assertEquals(1, DirsToNuke.getDirsToNuke().size());
        // Two entries, and autonuke was reloaded since: only the one of the section counts
        TestAutoNuke.install(_site, TestAutoNuke.rulesCheck("section=X", "nuke.mult=9"),
                TestAutoNuke.rulesCheck("section=TV", "nuke.mult=2"));
        nuke();
        assertEquals(List.of("2x " + BAD + " " + NO_GROUP), _nuked);
        _nuked.clear();
        _manager.checkAndStore(release, "bob");
        scan();
        TestAutoNuke.install(_site, TestAutoNuke.rulesCheck("section=X"));
        nuke();
        assertEquals(List.of(), _nuked);
        assertTrue(DirsToNuke.getDirsToNuke().empty());

        RulesCheckConfig all = TestAutoNuke.rulesCheck();
        ConfigData data = new ConfigData();
        assertFalse(all.process(data, release));
        assertEquals(List.of(NO_GROUP), data.getReturnData());
        _site.plugins.clear();
        assertTrue(all.process(new ConfigData(), release), "rules check not loaded");
    }

    private Config mp3Only() {
        return new MissingConfig(1, TestAutoNuke.config("missing=.*[.]m3u", "section=X", "nuke.reason=no m3u"));
    }

    /** The other types neither nuke a release that only the rules check has queued, nor give the reason */
    @Test
    void otherTypesHaveNoSayInAHandOver() throws Exception {
        for (boolean first : List.of(true, false)) {
            RulesCheckConfig rules = TestAutoNuke.rulesCheck();
            Config empty = new EmptyConfig(1, TestAutoNuke.config("nuke.reason=empty"));
            TestAutoNuke.install(_site, first ? new Config[]{rules, mp3Only(), empty}
                    : new Config[]{empty, mp3Only(), rules});
            _nuked.clear();
            DirectoryHandle release = release(BAD);
            _manager.checkAndStore(release, "bob");
            assertEquals(List.of("1x " + BAD + " " + NO_GROUP), scanAndNuke());

            _nuked.clear();
            _manager.checkAndStore(release, "bob");
            scan();
            _manager.override(release, "all", "op", "ok");
            nuke();
            assertEquals(List.of(), _nuked, "overridden");
            assertTrue(DirsToNuke.getDirsToNuke().empty());
            TestSite.delete(BAD);
        }
    }

    /** What MKD queued is for the other types, with their own delays */
    @Test
    void anItemOfAnotherTypeDoesNotNukeForTheRulesCheck() throws Exception {
        Config empty = new EmptyConfig(1, TestAutoNuke.config("nuke.reason=empty"));
        TestAutoNuke.install(_site, empty, TestAutoNuke.rulesCheck("nuke.delay=300"));
        DirectoryHandle release = release(BAD);
        DirsToCheck.getDirsToCheck().add(release);
        _manager.checkAndStore(release, "bob");
        scan();
        assertEquals(List.of("empty", NO_GROUP), DirsToNuke.getDirsToNuke().get().stream()
                .map(NukeItem::getReason).toList(), "each has its own item");
        _site.file(BAD + "/a.rar", 1);
        age(release);
        nuke();
        assertEquals(List.of(), _nuked, "not empty any more, and the rules check waits for its own delay");
        assertEquals(1, DirsToNuke.getDirsToNuke().size());
    }

    @Test
    void theEntryOfAnotherReleaseWithTheSameName() throws Exception {
        TestAutoNuke.install(_site, TestAutoNuke.rulesCheck("nuke.delay=30"));
        DirectoryHandle release = release(BAD);
        release.getInode().setCreationTime(release.lastModified());
        _manager.checkAndStore(release, "bob");
        scan();
        release.renameToUnchecked(new DirectoryHandle("/TV/Good-GRP"));
        DirectoryHandle again = TestSite.mkdir(BAD);
        _manager.checkAndStore(again, "bob");
        nuke();
        assertEquals(List.of(), _nuked, "made a moment ago");
        NukeItem item = DirsToNuke.getDirsToNuke().get().peek();
        assertEquals(again.lastModified() + TimeUnit.MINUTES.toMillis(30), item.getTime());
        age(again);
        nuke();
        assertEquals(List.of(), _nuked, "the queue has its time now");
    }

    /** minage counts for the other directory, also when it is longer than the delay */
    @Test
    void minageOfAnotherReleaseWithTheSameName() throws Exception {
        TestAutoNuke.install(_site, TestAutoNuke.rulesCheck("minage=30"));
        DirectoryHandle release = release(BAD);
        release.getInode().setCreationTime(release.lastModified());
        _manager.checkAndStore(release, "bob");
        scan();
        TestSite.delete(BAD);
        DirectoryHandle again = TestSite.mkdir(BAD);
        _manager.checkAndStore(again, "bob");
        nuke();
        assertEquals(List.of(), _nuked);
        assertEquals(again.lastModified() + TimeUnit.MINUTES.toMillis(30) + 1,
                DirsToNuke.getDirsToNuke().get().peek().getTime());
    }

    /** Or an uploader could keep a release for ever */
    @Test
    void changingTheReleaseDoesNotPostponeTheNuke() throws Exception {
        for (String option : List.of("nuke.delay=30", "minage=30")) {
            TestAutoNuke.install(_site, TestAutoNuke.rulesCheck(option));
            DirectoryHandle release = release(BAD);
            _manager.checkAndStore(release, "bob");
            scan();
            NukeItem item = DirsToNuke.getDirsToNuke().get().peek();
            assertTrue(item.getTime() < System.currentTimeMillis(), "due");
            release.setLastModified(System.currentTimeMillis());
            _site.file(BAD + "/new.txt", 1);
            // An older file moved in makes the directory look older too
            release.getInode().setCreationTime(release.creationTime() - 1000);
            nuke();
            assertEquals(List.of("1x " + BAD + " " + NO_GROUP), _nuked, option);
            _nuked.clear();
            TestSite.delete(BAD);
        }
    }

    @Test
    void maxageCountsBeforeTheNukeToo() throws Exception {
        TestAutoNuke.install(_site, TestAutoNuke.rulesCheck("maxage=120"));
        DirectoryHandle release = release(BAD);
        _manager.checkAndStore(release, "bob");
        scan();
        assertEquals(1, DirsToNuke.getDirsToNuke().size());
        release.setLastModified(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(3));
        nuke();
        assertEquals(List.of(), _nuked);
        assertTrue(DirsToNuke.getDirsToNuke().empty());
    }

    /** Nothing is announced as queued for a nuke that autonuke will not do */
    @Test
    void approvedOrTooOldIsNotAnnouncedAsANuke() throws Exception {
        DirectoryHandle release = release(BAD);
        release.addPluginMetaData(Approve.APPROVE, true);
        assertEquals("warn approved with SITE APPROVE", violation(_manager.checkAndStore(release, "bob")));
        release.removePluginMetaData(Approve.APPROVE);
        TestAutoNuke.install(_site, TestAutoNuke.rulesCheck("section=X"), TestAutoNuke.rulesCheck("maxage=30"));
        StageResult result = _manager.checkAndStore(release, "bob");
        assertEquals("warn older than autonuke.conf allows (maxage or dated)", violation(result));
        assertEquals(RulesCheckAnnouncer.KEY_WARN, RulesCheckAnnouncer.themeKey(result));
        assertTrue(DirsToCheck.getDirsToCheck().getHandedOver().isEmpty());
    }

    @Test
    void theReasonIsTextInTheAnnounceOfAutonuke() throws Exception {
        _site.configure(_manager, RULES.replace("No group", "No ${dir} $${x}"), "actions.max=nuke");
        DirectoryHandle release = release(BAD);
        _manager.checkAndStore(release, "bob");
        ConfigData data = new ConfigData();
        TestAutoNuke.rulesCheck().checkDirectory(data, release);
        assertEquals("rules tv/1 N: No ${dir} $${x}", data.getNukeItem().getReason());
        assertEquals("rules tv/1 N: No ${dir} $${x} Bad", ReplacerUtils.jprintf("${var1} ${dir}",
                Map.of("var1", data.getReturnData().getLast(), "dir", "Bad")));
    }

    /** The release is moved to a place without rules and back, or its rule file is broken for a moment */
    @Test
    void overridesOutliveAMomentWithoutRules() throws Exception {
        DirectoryHandle release = release(BAD);
        RulesCheckCommands.override(_manager, release, "N", "op", "why");
        _manager.checkAndStore(release, "bob");
        DirectoryHandle away = new DirectoryHandle("/X/Bad");
        release.renameToUnchecked(away);
        assertNull(_manager.checkAndStore(away, "bob"));
        RulesCheckResult stored = RulesCheckManager.stored(away);
        assertEquals(Map.of(), stored.getStages());
        assertEquals(1, stored.getOverrides().size());
        assertNull(RulesCheckList.variables(stored));

        // Another rule set there, with an override of its own for a rule with the same id
        String other = RULES.replace("name=tv", "name=x").replace("/TV/*", "/X/*");
        _site.configure(_manager, other, "actions.max=nuke");
        RulesCheckCommands.override(_manager, away, "N", "op", "there");
        _manager.checkAndStore(away, "bob");
        assertEquals(2, RulesCheckManager.stored(away).getOverrides().size());

        away.renameToUnchecked(release);
        _site.configure(_manager, RULES, "actions.max=nuke");
        _manager.checkAndStore(release, "bob");
        assertNull(_manager.nukeReason(release));

        // A newer version ends it, but not while some rule file is rejected
        _site.configure(_manager, RULES.replace("version=1", "version=2"), "actions.max=nuke", "ruleset.2=bad");
        _manager.checkAndStore(release, "bob");
        assertEquals(2, RulesCheckManager.stored(release).getOverrides().size());
        _site.configure(_manager, RULES.replace("version=1", "version=2"), "actions.max=nuke");
        _manager.checkAndStore(release, "bob");
        assertEquals(1, RulesCheckManager.stored(release).getOverrides().size(), "the one of the other set stays");
    }

    /** A stop of the master does not stop the plugins: what was removed is saved at once */
    @Test
    void siteDelqueueIsSavedAtOnce() throws Exception {
        DirsToNuke queue = DirsToNuke.getDirsToNuke();
        new AutoNuker().onRemoval(_manager::forgetRemoved);
        try {
            _manager.checkAndStore(release(BAD), "bob");
            _manager.checkAndStore(release("/TV/Bad2"), "bob");
            scan();
            assertTrue(queue.del(BAD));
            queue.removedByUser();
        } finally {
            new AutoNuker().onRemoval(null);
        }
        RulesCheckManager restarted = newManager(RULES, "actions.max=nuke");
        restarted.getNukes().load();
        assertEquals(1, restarted.getNukes().size());
        assertNull(restarted.getNukes().get(BAD));
    }

    /** SITE DELQUEUE, then a stop before the plugin looks at the queue again */
    @Test
    void siteDelqueueJustBeforeAStop() throws Exception {
        for (boolean delqueue : List.of(true, false)) {
            _manager.checkAndStore(release(BAD), "bob");
            scan();
            if (delqueue) {
                assertTrue(DirsToNuke.getDirsToNuke().del(BAD));
            }
            _manager.stopPlugin("test");
            DirsToNuke.getDirsToNuke().clear();
            RulesCheckManager restarted = newManager(RULES, "actions.max=nuke");
            restarted.getNukes().load();
            assertEquals(delqueue ? 0 : 1, restarted.getNukes().size());
            restarted.watchNukes(System.currentTimeMillis());
            assertEquals(delqueue ? 0 : 1, DirsToCheck.getDirsToCheck().getHandedOver().size());
            DirsToCheck.getDirsToCheck().del(BAD);
            TestSite.delete(BAD);
        }
    }

    @Test
    void siteDelqueueIsNotUndoneByAnotherType() throws Exception {
        TestAutoNuke.install(_site, new EmptyConfig(1, TestAutoNuke.config()), TestAutoNuke.rulesCheck());
        _manager.checkAndStore(release(BAD), "bob");
        scan();
        assertTrue(DirsToNuke.getDirsToNuke().del(BAD));
        assertEquals(List.of(), scanAndNuke());
        assertTrue(handedOver().isEmpty());
    }

    @Test
    void packagingIsNukedOnlyAfterTheFinalResult() throws Exception {
        DirectoryHandle release = TestSite.mkdir(REL);
        _site.file(REL + "/a.rar", 1);
        _manager.completed(release, "bob");
        assertEquals("warn not final", violation(stage(release, "pack")));
        age(release);
        DirsToCheck.getDirsToCheck().handOver(release, RulesCheckConfig.class);
        assertEquals(List.of(), scanAndNuke());

        _manager.settleDue(System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(11));
        assertEquals("nuke null", violation(stage(release, "pack")));
        assertEquals(List.of("1x " + REL + " " + NO_NFO), scanAndNuke());
    }

    @Test
    void theNfoCameBeforeTheNuke() throws Exception {
        DirectoryHandle release = release(REL);
        _manager.checkAllAndStore(release, "op");
        scan();
        assertEquals(1, DirsToNuke.getDirsToNuke().size());
        _site.file(REL + "/a.nfo", 1);
        nuke();
        assertEquals(List.of(), _nuked);
    }

    @Test
    void anOfflineSlaveStopsTheNuke() throws Exception {
        DirectoryHandle release = release(REL);
        _site.file(REL + "/a.rar", 1);
        _manager.checkAllAndStore(release, "op");
        age(release);
        scan();
        assertEquals(1, DirsToNuke.getDirsToNuke().size());
        _site.slave.setAvailable(false);
        nuke();
        assertEquals(List.of(), _nuked);
    }

    @Test
    void mediaDataThatDisappearsStopsTheNuke() throws Exception {
        DirectoryHandle release = release(REL);
        _site.file(REL + "/a.nfo", 1);
        MediaInfo media = new MediaInfo();
        media.addVideoInfo(new HashMap<>(Map.of("Format", "HEVC")));
        var sample = _site.file(REL + "/a.mkv", 1);
        sample.addPluginMetaData(MediaInfo.MEDIAINFO, media);
        _manager.mediaRead(release);
        assertEquals("rules tv/1 M: Wrong codec", _manager.nukeReason(release));
        sample.removePluginMetaData(MediaInfo.MEDIAINFO);
        assertNull(_manager.nukeReason(release));
    }

    @Test
    void aRegexThatTakesTooLongStopsTheNuke() throws Exception {
        String rules = "name=t\nversion=1\nbind.1=/TV/*\nrule.1.id=R\nrule.1.check=name.regex\n"
                + "rule.1.pattern=%s\nrule.1.action=nuke\n";
        DirectoryHandle release = release("/TV/" + "a".repeat(60) + "!");
        _site.configure(_manager, rules.formatted("b"), "actions.max=nuke");
        _manager.checkAndStore(release, "bob");
        assertNotNull(_manager.nukeReason(release));
        _site.configure(_manager, rules.formatted("^(a|aa)+\\1!!$"), "actions.max=nuke");
        assertNull(_manager.nukeReason(release));
        assertEquals(StageResult.UNKNOWN, _manager.checkAndStore(release, "bob").getStatus());
    }

    @Test
    void overrides() throws Exception {
        DirectoryHandle release = release(REL);
        _manager.checkAllAndStore(release, "op");
        scan();
        assertEquals("Rule P is overridden for " + REL,
                RulesCheckCommands.override(_manager, release, "p", "op", "no nfo exists").getMessage());
        nuke();
        assertEquals(List.of(), _nuked);

        Map<String, StageResult> again = _manager.checkAllAndStore(release, "op");
        assertEquals(StageResult.FAIL, again.get("pack").getStatus());
        assertTrue(handedOver().isEmpty(), "kept by a new check");
        assertTrue(RulesCheckCommands.report(_manager, REL, again).getComment().contains(
                "P [nuke] NFO is missing (0 *.nfo, at least 1 expected), overridden by op: no nfo exists"));

        _site.configure(_manager, RULES.replace("version=1", "version=2"), "actions.max=nuke");
        _manager.checkAllAndStore(release, "op");
        assertEquals(List.of(), RulesCheckManager.stored(release).getOverrides());
        assertEquals(1, scanAndNuke().size(), "an override ends with the version");
    }

    @Test
    void overrideOfAllRulesBeforeAnyCheckAndOfAnUnknownRule() throws Exception {
        DirectoryHandle release = release(BAD);
        assertEquals(200, RulesCheckCommands.override(_manager, release, "ALL", "op", "x\u0002y").getCode());
        assertEquals("x?y", RulesCheckManager.stored(release).getOverrides().getFirst().getReason());
        _manager.checkAndStore(release, "bob");
        assertTrue(handedOver().isEmpty());
        assertNull(_manager.nukeReason(release));
        assertEquals("overridden", RulesCheckList.status(RulesCheckManager.stored(release)));

        assertEquals("No rule set of " + BAD + " has the rule X9, see SITE RULESET " + BAD,
                RulesCheckCommands.override(_manager, release, "X9", "op", "why").getMessage());
        assertEquals(550, RulesCheckCommands.override(_manager, TestSite.mkdir("/X/Rel"), "all", "op", "w").getCode());
    }

    @Test
    void aRestartKeepsTheNuke() throws Exception {
        DirectoryHandle release = release(REL);
        _site.file(REL + "/a.rar", 1);
        _manager.checkAllAndStore(release, "op");
        age(release);
        DirsToCheck.getDirsToCheck().getHandedOver().clear();

        RulesCheckManager restarted = newManager(RULES, "actions.max=nuke");
        restarted.getNukes().load();
        _site.slave.setAvailable(false);
        long now = System.currentTimeMillis();
        restarted.watchNukes(now);
        assertTrue(handedOver().isEmpty(), "waits for the slave");
        _site.slave.setAvailable(true);
        restarted.watchNukes(now + TimeUnit.MINUTES.toMillis(6));
        assertEquals(1, handedOver().size());
        assertEquals(List.of("1x " + REL + " " + NO_NFO), scanAndNuke());

        restarted.watchNukes(now + TimeUnit.MINUTES.toMillis(7));
        assertEquals(0, restarted.getNukes().size());
        assertTrue(handedOver().isEmpty());
    }

    @Test
    void siteDelqueueIsRespected() throws Exception {
        _manager.checkAndStore(release(BAD), "bob");
        _manager.watchNukes(System.currentTimeMillis());
        assertEquals(1, _manager.getNukes().size());
        DirsToCheck.getDirsToCheck().del(BAD);
        _manager.watchNukes(System.currentTimeMillis());
        assertEquals(0, _manager.getNukes().size());
        _manager.watchNukes(System.currentTimeMillis());
        assertTrue(handedOver().isEmpty());
    }

    /** Two releases can be checked in the same millisecond */
    @Test
    void siteDelqueueOfReleasesCheckedAtTheSameTime() throws Exception {
        TestAutoNuke.install(_site);
        DirectoryHandle first = release(BAD);
        DirectoryHandle second = release("/TV/Bad2");
        StageResult result = _manager.checkAndStore(first, "bob");
        _manager.checkAndStore(second, "bob");
        TestAutoNuke.install(_site, TestAutoNuke.rulesCheck());
        _manager.handOver(first, result, "bob");
        _manager.handOver(second, result, "bob");
        assertEquals(2, handedOver().size());
        DirsToCheck.getDirsToCheck().del(BAD);
        DirsToCheck.getDirsToCheck().del("/TV/Bad2");
        _manager.watchNukes(System.currentTimeMillis());
        assertTrue(handedOver().isEmpty());
        assertEquals(0, _manager.getNukes().size());
    }

    @Test
    void wipedAndMadeAgainBeforeTheNuke() throws Exception {
        _manager.checkAndStore(release(BAD), "bob");
        scan();
        TestSite.delete(BAD);
        release(BAD);
        nuke();
        assertEquals(List.of(), _nuked, "the new directory has not been checked");
    }

    @Test
    void announceOfANuke() throws Exception {
        StageResult result = _manager.checkAndStore(release(BAD), "bob");
        assertEquals(RulesCheckAnnouncer.KEY_NUKE, RulesCheckAnnouncer.themeKey(result));
        Map<String, Object> env = new HashMap<>();
        RulesCheckAnnouncer.fillResult(env, result, 3);
        assertEquals("nuke", env.get("action"));
        Properties theme = new Properties();
        try (var in = getClass().getResourceAsStream(
                "/master/config/themes/irc/rulescheck.announcer.theme.default")) {
            theme.load(in);
        }
        assertTrue(theme.containsKey(RulesCheckAnnouncer.KEY_NUKE));
    }

    /** Results and state files written before overrides and limits existed */
    @Test
    void olderStoredResultsStillLoad() throws Exception {
        _manager = newManager(RULES);
        DirectoryHandle release = release(BAD);
        _manager.checkAndStore(release, "bob");
        RulesCheckResult old = TestSite.withoutPhase4Fields(RulesCheckManager.stored(release));
        assertEquals(List.of(), old.getOverrides());
        StageResult name = old.getStage("name");
        assertEquals(name.getViolations(), old.getActive(name));
        assertNull(name.getViolations().getFirst().getLimit());
        assertEquals("1 warn", RulesCheckList.status(old));
        assertNotNull(old.withStage("name", name).getOverrides());
        assertFalse(Files.exists(dir.resolve("rulescheck-nukes.json")), "nothing was queued");
    }
}
