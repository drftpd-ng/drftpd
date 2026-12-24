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

import org.drftpd.autonuke.master.ConfigData;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.rulescheck.master.metadata.StageResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The mediainfo plugin is optional. The plugin is loaded here by a class loader that does not have its classes, as on a
 * site without its jars.
 */
class WithoutMediaInfoTest {

    /** Loads the classes of DrFTPD again, all but those of these packages */
    static final class Without extends ClassLoader {

        private final List<String> _missing;

        Without(String... missing) {
            super(Without.class.getClassLoader());
            _missing = List.of(missing);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (_missing.stream().anyMatch(name::startsWith)) {
                throw new ClassNotFoundException(name);
            }
            if (!name.startsWith("org.drftpd.")) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded != null) {
                    return loaded;
                }
                try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                    if (in == null) {
                        throw new ClassNotFoundException(name);
                    }
                    byte[] code = in.readAllBytes();
                    return defineClass(name, code, 0, code.length);
                } catch (IOException e) {
                    throw new ClassNotFoundException(name, e);
                }
            }
        }
    }

    static void run(Path dir, String scenario, String... missing) throws Throwable {
        Without loader = new Without(missing);
        ClassLoader before = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(loader);
        try {
            var method = loader.loadClass(WithoutMediaInfoTest.class.getName()).getDeclaredMethod(scenario, Path.class);
            method.setAccessible(true);
            method.invoke(null, dir);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    @Test
    void startsAndChecksWithoutMediainfo(@TempDir Path dir) throws Throwable {
        run(dir, "scenario", "org.drftpd.mediainfo.");
    }

    @Test
    void startsAndChecksWithoutAutonuke(@TempDir Path dir) throws Throwable {
        run(dir, "scenario", "org.drftpd.mediainfo.", "org.drftpd.autonuke.");
        run(dir, "nukeScenario", "org.drftpd.autonuke.");
    }

    /** Autonuke calls the RulesCheck type on a site without the bot too */
    @Test
    void theRulesCheckTypeWorksWithoutTheSitebot(@TempDir Path dir) throws Throwable {
        run(dir, "typeScenario", "org.drftpd.master.sitebot.");
    }

    @SuppressWarnings("unused")
    private static void typeScenario(Path dir) throws Exception {
        try (TestSite site = new TestSite(dir)) {
            RulesCheckManager manager = new RulesCheckManager(site.stateFile());
            site.plugins.add(manager);
            site.autonuke();
            site.configure(manager, "name=tv\nversion=1\nbind.1=/TV/*\nrule.1.id=N\nrule.1.check=name.group\n"
                    + "rule.1.action=nuke\n", "actions.max=nuke");
            DirectoryHandle release = TestSite.mkdir("/TV/Bad");
            manager.checkAndStore(release, "op");
            ConfigData data = new ConfigData();
            assertFalse(TestAutoNuke.rulesCheck().process(data, release));
            assertEquals("rules tv/1 N: name.group", data.getReturnData().getLast());
        }
    }

    @SuppressWarnings("unused")
    private static void nukeScenario(Path dir) throws Exception {
        try (TestSite site = new TestSite(dir)) {
            RulesCheckManager manager = new RulesCheckManager(site.stateFile());
            site.configure(manager, "name=tv\nversion=1\nbind.1=/TV/*\nrule.1.id=N\nrule.1.check=name.group\n"
                    + "rule.1.action=nuke\n", "actions.max=nuke");
            assertEquals("the autonuke plugin is not installed", manager.checkAndStore(TestSite.mkdir("/TV/Bad"), "op")
                    .getViolations().getFirst().getLimit());
        }
    }

    @SuppressWarnings("unused")
    private static void scenario(Path dir) throws Exception {
        assertThrows(ClassNotFoundException.class, () -> Class.forName("org.drftpd.mediainfo.common.MediaInfo"));
        String rules = """
                name=tv
                version=1
                bind.1=/TV/*
                rule.1.id=N
                rule.1.check=name.group
                rule.2.id=P
                rule.2.check=pack.count
                rule.2.glob=*.nfo
                rule.2.min=1
                """;
        try (TestSite site = new TestSite(dir)) {
            RulesCheckManager manager = new RulesCheckManager(site.stateFile());
            manager.startPlugin();
            try {
                site.configure(manager, rules);
                assertNull(manager.getSlots().getFirst().error());
                DirectoryHandle release = TestSite.mkdir("/TV/Rel-GRP");
                site.file("/TV/Rel-GRP/a.mkv", 1);
                assertEquals(List.of("name", "pack"), List.copyOf(manager.checkAll(release).keySet()));
                assertEquals(StageResult.FAIL, manager.checkAllAndStore(release, "op").get("pack").getStatus());
                manager.recheckFiles(release, "op");

                site.configure(manager, rules + "rule.3.id=M\nrule.3.check=media.bitrate\nrule.3.min=1\n");
                assertEquals("tv.rules:11: 'media.bitrate' needs the mediainfo plugin, which is not installed",
                        manager.getSlots().getFirst().error().getMessage());
            } finally {
                manager.stopPlugin("test");
            }
            assertNotNull(GlobalContext.getEventService());
        }
    }
}
