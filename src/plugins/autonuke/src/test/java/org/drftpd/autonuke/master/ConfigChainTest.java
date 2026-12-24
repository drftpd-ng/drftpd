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

import org.drftpd.common.extensibility.PluginInterface;
import org.drftpd.common.misc.CaseInsensitiveHashMap;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.approve.metadata.Approve;
import org.drftpd.master.sections.def.SectionManager;
import org.drftpd.master.slavemanagement.DummyRemoteSlave;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.slavemanagement.SlaveManager;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Several of the existing types in one autonuke.conf, from the scan to the nuke. These tests describe what the types
 * have always done, also where that is surprising: a new kind of type must not change it.
 */
class ConfigChainTest {

    private static final RemoteSlave SLAVE = new DummyRemoteSlave("slave1");
    private static final String TV = "/AUTONUKETV";
    private static final String MP3 = "/AUTONUKEMP3";
    private static final String REL = TV + "/Rel-GRP";
    private static final long MINUTE = 60000;

    private static class TestContext extends GlobalContext {
        private final List<PluginInterface> _loaded = new ArrayList<>();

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

        @Override
        public List<PluginInterface> getPlugins() {
            return _loaded;
        }

        static void reset() {
            _gctx = null;
        }
    }

    private TestContext _context;
    private DirectoryHandle _release;
    private final List<String> _nuked = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        _context = new TestContext();
        delete(TV);
        delete(MP3);
        mkdir(TV);
        mkdir(MP3);
        _release = mkdir(REL);
        age(60);
        AutoNukeSettings.getSettings().setExcludedDirs("");
        AutoNukeSettings.getSettings().setExcludedSubDirs("");
        AutoNukeSettings.getSettings().clearExcludedSections();
        AutoNukeSettings.getSettings().setDebug(false);
        DirsToCheck.getDirsToCheck().clear();
        DirsToNuke.getDirsToNuke().clear();
    }

    @AfterEach
    void tearDown() {
        delete(TV);
        delete(MP3);
        AutoNukeSettings.getSettings().setDebug(true);
        DirsToCheck.getDirsToCheck().clear();
        DirsToNuke.getDirsToNuke().clear();
        TestContext.reset();
    }

    private static void delete(String path) {
        try {
            new DirectoryHandle(path).deleteUnchecked();
        } catch (FileNotFoundException e) {
            // was not there
        }
    }

    private static DirectoryHandle mkdir(String path) throws Exception {
        DirectoryHandle dir = new DirectoryHandle(path);
        return dir.getParent().createDirectoryUnchecked(dir.getName(), "alice", "group");
    }

    private void age(long minutes) throws Exception {
        _release.setLastModified(System.currentTimeMillis() - minutes * MINUTE);
    }

    private static Properties config(String... lines) {
        Properties p = new Properties();
        p.setProperty("1.minage", "0");
        p.setProperty("1.nuke.delay", "0");
        for (String line : lines) {
            p.setProperty("1." + line.substring(0, line.indexOf('=')), line.substring(line.indexOf('=') + 1));
        }
        return p;
    }

    private void chain(Config... types) {
        ConfigChain chain = new ConfigChain(new CaseInsensitiveHashMap<>()) {
            @Override
            public void reload() {
                // no autonuke.conf
            }

            @Override
            public Collection<Config> getConfigs() {
                return List.of(types);
            }
        };
        _context.getPlugins().clear();
        _context.getPlugins().add(new AutoNukeManager() {
            @Override
            public ConfigChain getConfigChain() {
                return chain;
            }
        });
    }

    private static void scan() {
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

    private static List<String> queued() {
        return DirsToNuke.getDirsToNuke().get().stream().map(NukeItem::getReason).toList();
    }

    private static MissingConfig missing(String what, String... lines) {
        Properties p = config(lines);
        p.setProperty("1.missing", what);
        p.setProperty("1.nuke.reason", "no " + what);
        return new MissingConfig(1, p);
    }

    private static EmptyConfig empty(String... lines) {
        Properties p = config(lines);
        p.setProperty("1.nuke.reason", "empty");
        return new EmptyConfig(1, p);
    }

    @Test
    void theFirstTypeThatFindsSomethingQueues() {
        chain(missing("a", "section=AUTONUKEMP3"), missing("b", "maxage=30"), missing("c"), empty());
        DirsToCheck.getDirsToCheck().add(_release);
        scan();
        assertEquals(List.of("no c"), queued());
        assertTrue(DirsToCheck.getDirsToCheck().empty());
    }

    @Test
    void aReleaseWaitsForEveryTypeOfItsSection() throws Exception {
        mkdir(REL + "/a");
        chain(missing("a"), empty("minage=90"), missing("b", "section=AUTONUKEMP3"));
        DirsToCheck.getDirsToCheck().add(_release);
        scan();
        assertEquals(1, DirsToCheck.getDirsToCheck().size(), "too young for the second type");
        age(100);
        scan();
        assertTrue(DirsToCheck.getDirsToCheck().empty());
    }

    /** Right before the nuke every type is asked, in any section and of any age, and the first one names the reason */
    @Test
    void beforeTheNukeEveryTypeIsAsked() throws Exception {
        MissingConfig own = missing("c", "nuke.mult=2");
        chain(own);
        DirsToCheck.getDirsToCheck().add(_release);
        scan();
        chain(missing("a", "section=AUTONUKEMP3", "minage=9999", "nuke.delay=9999", "nuke.mult=5"), own);
        nuke();
        assertEquals(List.of("5x " + REL + " no a"), _nuked);
        assertTrue(DirsToNuke.getDirsToNuke().empty());
    }

    @Test
    void okBeforeTheNuke() throws Exception {
        chain(missing("c"), missing("d"));
        DirsToCheck.getDirsToCheck().add(_release);
        scan();
        mkdir(REL + "/c");
        mkdir(REL + "/d");
        nuke();
        assertEquals(List.of(), _nuked);
        assertTrue(DirsToNuke.getDirsToNuke().empty());
    }

    @Test
    void approved() throws Exception {
        chain(missing("c"), empty());
        DirsToCheck.getDirsToCheck().add(_release);
        scan();
        _release.addPluginMetaData(Approve.APPROVE, true);
        nuke();
        DirsToCheck.getDirsToCheck().add(_release);
        scan();
        assertEquals(List.of(), _nuked);
        assertTrue(DirsToCheck.getDirsToCheck().empty() && DirsToNuke.getDirsToNuke().empty());
    }

    /** One item for a directory, and its time stays the one of the first scan */
    @Test
    void theTimeOfTheFirstItemCounts() throws Exception {
        chain(missing("c", "nuke.delay=30"), empty("nuke.delay=30"));
        DirsToCheck.getDirsToCheck().add(_release);
        scan();
        age(10);
        DirsToCheck.getDirsToCheck().add(_release);
        scan();
        assertEquals(List.of("no c"), queued());
        nuke();
        assertEquals(List.of("1x " + REL + " no c"), _nuked);
    }

    @Test
    void delqueue() throws Exception {
        mkdir(REL + "/CD1");
        NukeItem release = new NukeItem(1, _release, "r", 1, false, false);
        NukeItem disc = new NukeItem(1, new DirectoryHandle(REL + "/CD1"), "s", 1, true, false);
        DirsToNuke queue = DirsToNuke.getDirsToNuke();
        assertTrue(queue.add(release));
        assertFalse(queue.add(new NukeItem(2, _release, "again", 1, false, false)));
        assertTrue(queue.add(disc));
        assertTrue(queue.del(_release));
        assertEquals(List.of("s"), queued(), "one at a time");
        assertTrue(queue.del(REL));
        assertFalse(queue.del(REL));
    }
}
