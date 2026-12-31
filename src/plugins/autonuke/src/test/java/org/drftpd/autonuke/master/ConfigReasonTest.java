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
package org.drftpd.autonuke.master;

import org.drftpd.autonuke.master.imdb.IMDBConfig;
import org.drftpd.common.vfs.CaseInsensitiveTreeMap;
import org.drftpd.imdb.common.IMDBInfo;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.sections.def.SectionManager;
import org.drftpd.master.slavemanagement.DummyRemoteSlave;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.slavemanagement.SlaveManager;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.zipscript.common.sfv.SFVInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.FileNotFoundException;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The existing types nuke with x.nuke.reason, also since a type can name a reason of its own.
 */
class ConfigReasonTest {

    private static final RemoteSlave SLAVE = new DummyRemoteSlave("slave1");

    private static class TestContext extends GlobalContext {
        TestContext() {
            _gctx = this;
            _sectionManager = new SectionManager();
            _slaveManager = new SlaveManager("test") {
                @Override
                public RemoteSlave getRemoteSlave(String name) {
                    return SLAVE;
                }
            };
        }

        static void reset() {
            _gctx = null;
        }
    }

    private static final String SECTION = "/AUTONUKETEST";
    private static final String REL = SECTION + "/Rel-GRP";

    private DirectoryHandle _release;

    @BeforeEach
    void setUp() throws Exception {
        new TestContext();
        delete();
        mkdir(SECTION);
        _release = mkdir(REL);
        _release.setLastModified(1000);
        AutoNukeSettings.getSettings().setExcludedDirs("(?i)excluded.*");
        AutoNukeSettings.getSettings().setExcludedSubDirs("Approved.*");
        AutoNukeSettings.getSettings().clearExcludedSections();
        DirsToCheck.getDirsToCheck().clear();
    }

    @AfterEach
    void tearDown() {
        delete();
        AutoNukeSettings.getSettings().setExcludedDirs("");
        AutoNukeSettings.getSettings().setExcludedSubDirs("");
        AutoNukeSettings.getSettings().clearExcludedSections();
        DirsToCheck.getDirsToCheck().clear();
        TestContext.reset();
    }

    private static void delete() {
        try {
            new DirectoryHandle(SECTION).deleteUnchecked();
        } catch (FileNotFoundException e) {
            // was not there
        }
    }

    private static DirectoryHandle mkdir(String path) throws Exception {
        DirectoryHandle dir = new DirectoryHandle(path);
        return dir.getParent().createDirectoryUnchecked(dir.getName(), "alice", "group");
    }

    private static Properties config(String... lines) {
        Properties p = new Properties();
        for (String line : lines) {
            p.setProperty("1." + line.substring(0, line.indexOf('=')), line.substring(line.indexOf('=') + 1));
        }
        return p;
    }

    private NukeItem check(Config config) {
        ConfigData data = new ConfigData();
        config.checkDirectory(data, _release);
        return data.getNukeItem();
    }

    private void assertNuked(Config config, String reason) {
        NukeItem item = check(config);
        assertNotNull(item);
        assertEquals(reason, item.getReason());
        assertEquals(REL, item.getDir().getPath());
        assertFalse(item.isSubdir());
    }

    @Test
    void empty() throws Exception {
        NukeItem item = check(new EmptyConfig(1, config("nuke.reason=auto.empty", "nuke.mult=3", "nuke.delay=2")));
        assertEquals("auto.empty", item.getReason());
        assertEquals(3, item.getMultiplier());
        assertEquals(1000 + 120000, item.getTime());
        assertNuked(new EmptyConfig(1, config()), "autonuke");
    }

    @Test
    void missing() throws Exception {
        MissingConfig config = new MissingConfig(1, config("missing=Sample", "nuke.reason=auto.missing.sample"));
        assertNuked(config, "auto.missing.sample");
        mkdir(REL + "/Sample");
        assertNull(check(config));
    }

    @Test
    void incomplete() throws Exception {
        IncompleteConfig config = new IncompleteConfig(1, config("nuke.reason=auto.incomplete"));
        assertNull(check(config), "no sfv");
        SFVInfo sfv = new SFVInfo();
        sfv.setSFVFileName("a.sfv");
        var entries = new CaseInsensitiveTreeMap<String, Long>();
        entries.put("a.rar", 1L);
        sfv.setEntries(entries);
        var sfvFile = _release.createFileUnchecked("a.sfv", "alice", "group", SLAVE);
        sfv.setChecksum(sfvFile.getCheckSumCached());
        _release.addPluginMetaData(SFVInfo.SFVINFO, sfv);
        assertNuked(config, "auto.incomplete");
    }

    @Test
    void imdb() throws Exception {
        IMDBConfig config = new IMDBConfig(1, config("imdb.field=Rating", "imdb.operator=<", "imdb.value=70",
                "nuke.reason=auto.imdb"));
        assertNull(check(config));
        IMDBInfo info = new IMDBInfo();
        info.setRating(50);
        _release.addPluginMetaData(IMDBInfo.IMDBINFO, info);
        assertNuked(config, "auto.imdb");
    }

    @Test
    void subdirectory() throws Exception {
        mkdir(REL + "/CD1");
        ConfigData data = new ConfigData();
        new MissingConfig(1, config("missing=CD1", "subdirs=CD.*", "nuke.reason=r")).checkDirectory(data, _release);
        assertEquals("r", data.getNukeItem().getReason());
        assertEquals(REL + "/CD1", data.getNukeItem().getDir().getPath());
        assertTrue(data.getNukeItem().isSubdir());
    }

    /** A type of its own reason, as the rules check plugin has */
    @Test
    void aTypeCanNameItsReason() {
        assertNuked(new Config(1, config("nuke.reason=unused")) {
            @Override
            public boolean process(ConfigData configData, DirectoryHandle dir) {
                configData.addReturnData("because");
                return false;
            }

            @Override
            protected String reasonFor(ConfigData configData, DirectoryHandle dir) {
                return configData.getReturnData().getLast();
            }
        }, "because");
    }

    @Test
    void sections() throws Exception {
        assertTrue(new EmptyConfig(1, config()).coversSection(_release));
        assertTrue(new EmptyConfig(1, config("section=AUTONUKETEST")).coversSection(_release));
        AutoNukeSettings.getSettings().addExcludedSection(
                GlobalContext.getGlobalContext().getSectionManager().getSection("AUTONUKETEST"));
        assertFalse(new EmptyConfig(1, config()).coversSection(_release));
        assertFalse(AutoNukeHook.isEligible(_release));
    }

    @Test
    void whatMkdQueues() throws Exception {
        mkdir(REL + "/CD1");
        mkdir(SECTION + "/Excluded-GRP");
        mkdir(SECTION + "/Done-GRP");
        mkdir(SECTION + "/Done-GRP/Approved.by.op");
        for (String path : List.of(REL, REL + "/CD1", SECTION, SECTION + "/Excluded-GRP", SECTION + "/Done-GRP")) {
            DirectoryHandle dir = new DirectoryHandle(path);
            new AutoNukeHook().doMKDPostHook(new CommandRequest(dir.getName(), "MKD", dir.getParent(), "alice"),
                    new CommandResponse(257, "ok"));
        }
        new AutoNukeHook().doMKDPostHook(new CommandRequest("Rel-GRP", "MKD", new DirectoryHandle(SECTION), "alice"),
                new CommandResponse(550, "failed"));
        assertEquals(List.of(REL), DirsToCheck.getDirsToCheck().get().stream().map(DirectoryHandle::getPath).toList());
    }
}
