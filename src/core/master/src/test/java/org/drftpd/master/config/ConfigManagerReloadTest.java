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
package org.drftpd.master.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SITE RELOAD must choose again between perms.conf and perms.conf.dist, and must never expose a half loaded
 * configuration while it reads the file.
 */
class ConfigManagerReloadTest {
    @TempDir
    Path dir;

    /** A ConfigManager that resolves perms.conf / perms.conf.dist in the temp directory, like ConfigLoader does. */
    private class TestManager extends ConfigManager {
        Properties main = new Properties();
        Runnable duringBuild = () -> {
        };

        @Override
        File resolvePermsFile() {
            duringBuild.run();
            File conf = dir.resolve("perms.conf").toFile();
            if (conf.exists()) {
                return conf;
            }
            File dist = dir.resolve("perms.conf.dist").toFile();
            if (!dist.exists()) {
                // what ConfigLoader.loadConfigFile does
                throw new RuntimeException("Cant find config file config/perms.conf.dist");
            }
            return dist;
        }

        @Override
        Properties readMainProperties() {
            return main;
        }
    }

    private void write(String name, String content) throws IOException {
        Files.writeString(dir.resolve(name), content, StandardCharsets.UTF_8);
    }

    @Test
    void permsConfCreatedAfterStartupIsPickedUp() throws IOException {
        write("perms.conf.dist", "login_prompt from dist\n");
        TestManager cm = new TestManager();
        cm.reload();
        assertEquals("from dist", cm.getLoginPrompt());

        write("perms.conf", "login_prompt from conf\n");
        cm.reload();
        assertEquals("from conf", cm.getLoginPrompt());
    }

    @Test
    void removedPermsConfFallsBackToDist() throws IOException {
        write("perms.conf.dist", "login_prompt from dist\nmax_users 7 3\n");
        write("perms.conf", "login_prompt from conf\n");
        TestManager cm = new TestManager();
        cm.reload();
        assertEquals("from conf", cm.getLoginPrompt());
        assertEquals(1, cm.getMaxUsersTotal());

        Files.delete(dir.resolve("perms.conf"));
        cm.reload();
        assertEquals("from dist", cm.getLoginPrompt());
        assertEquals(7, cm.getMaxUsersTotal());
        assertEquals(3, cm.getMaxUsersExempt());
    }

    @Test
    void valuesRemovedFromTheFileAreResetOnReload() throws IOException {
        write("perms.conf", "max_users 9 4\nhideinstats a\n");
        TestManager cm = new TestManager();
        cm.reload();
        assertEquals(9, cm.getMaxUsersTotal());
        assertEquals("a ", cm.getHideInStats());

        write("perms.conf", "hideinstats a\n");
        cm.reload();
        assertEquals(1, cm.getMaxUsersTotal());
        assertEquals(0, cm.getMaxUsersExempt());
        // reloading must not append to the previous value
        assertEquals("a ", cm.getHideInStats());
    }

    @Test
    void masterConfValuesChangeOnReload() throws IOException {
        // what an option read from master.conf on each command (such as epsv_prefer_ipv6) relies on
        write("perms.conf", "max_users 9 4\n");
        TestManager cm = new TestManager();
        cm.main.setProperty("epsv_prefer_ipv6", "0");
        cm.reload();
        assertEquals("0", cm.getMainProperties().getProperty("epsv_prefer_ipv6"));

        Properties edited = new Properties();
        edited.setProperty("epsv_prefer_ipv6", "1");
        cm.main = edited;
        cm.reload();
        assertEquals("1", cm.getMainProperties().getProperty("epsv_prefer_ipv6"));

        cm.main = new Properties();
        cm.reload();
        assertNull(cm.getMainProperties().getProperty("epsv_prefer_ipv6"));
    }

    @Test
    void oldConfigurationStaysActiveWhileReloading() throws IOException {
        write("perms.conf", "login_prompt first\nmax_users 5 1\n");
        TestManager cm = new TestManager();
        cm.reload();

        write("perms.conf", "login_prompt second\nmax_users 6 2\n");
        String[] seen = new String[2];
        // from another thread, as a connected user would
        cm.duringBuild = observeFromOtherThread(cm, seen);
        cm.reload();

        assertEquals("first", seen[0]);
        assertEquals("5", seen[1]);
        assertEquals("second", cm.getLoginPrompt());
        assertEquals(6, cm.getMaxUsersTotal());
    }

    private Runnable observeFromOtherThread(ConfigManager cm, String[] seen) {
        return () -> {
            Thread t = new Thread(() -> {
                seen[0] = cm.getLoginPrompt();
                seen[1] = String.valueOf(cm.getMaxUsersTotal());
            });
            t.start();
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
    }

    @Test
    void missingPermsFilesKeepThePreviousConfigurationAndReportFailure() throws IOException {
        write("perms.conf", "login_prompt kept\n");
        TestManager cm = new TestManager();
        cm.reload();

        Files.delete(dir.resolve("perms.conf"));   // and there is no .dist either
        ConfigManager.ReloadFailedException e = assertThrows(ConfigManager.ReloadFailedException.class, cm::reload);
        assertTrue(e.getMessage().contains("NOT reloaded"), e.getMessage());
        assertEquals("kept", cm.getLoginPrompt());
    }

    @Test
    void missingPermsFilesAtStartupStillFail() {
        assertThrows(RuntimeException.class, () -> new TestManager().reload());
    }

    @Test
    void invalidLineOnReloadKeepsThePreviousConfigurationEntirely() throws IOException {
        write("perms.conf", "login_prompt old\nmax_users 5 1\n");
        TestManager cm = new TestManager();
        cm.reload();

        write("perms.conf", "login_prompt new\nmax_users x y\npasv_ports 5000\nhide_ips false\n");
        ConfigManager.ReloadFailedException e = assertThrows(ConfigManager.ReloadFailedException.class, cm::reload);
        assertTrue(e.getMessage().contains("NOT reloaded"), e.getMessage());
        // the first bad line is named, with its line number and content
        assertTrue(e.getMessage().contains("perms.conf line 2 'max_users x y'"), e.getMessage());
        assertEquals("old", cm.getLoginPrompt());
        assertEquals(5, cm.getMaxUsersTotal());
        assertTrue(cm.getHideIps());
    }

    @Test
    void missingTokenAndBadPortRangeAreInvalidLines() throws IOException {
        for (String bad : new String[]{"max_users", "max_users 5", "pasv_ports 5000", "pasv_ports a-b", "pasv_addr"}) {
            write("perms.conf", "login_prompt ok\n");
            TestManager cm = new TestManager();
            cm.reload();
            write("perms.conf", "login_prompt changed\n" + bad + "\n");
            assertThrows(ConfigManager.ReloadFailedException.class, cm::reload, bad);
            assertEquals("ok", cm.getLoginPrompt(), bad);
        }
    }

    @Test
    void invalidLineAtStartupRefusesToStartNamingTheLine() throws IOException {
        write("perms.conf", "login_prompt x\nmax_users x y\n");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> new TestManager().reload());
        assertTrue(e.getMessage().contains("perms.conf line 2 'max_users x y'"), e.getMessage());
    }

    @Test
    void unknownBouncerHostFailsAReloadButNotStartup() throws IOException {
        write("perms.conf", "bouncer_ips 127.0.0.1 no-such-host.invalid\nlogin_prompt new\n");
        TestManager cm = new TestManager();
        cm.reload();   // startup: the host is skipped, the rest is loaded
        assertEquals("new", cm.getLoginPrompt());
        assertEquals(1, cm.getBouncerIps().size());

        write("perms.conf", "bouncer_ips no-such-host.invalid\nlogin_prompt newer\n");
        assertThrows(ConfigManager.ReloadFailedException.class, cm::reload);
        assertEquals("new", cm.getLoginPrompt());
    }

    @Test
    void unknownDirectivesStayIgnoredButAreReported() throws IOException {
        write("perms.conf", "login_prompt a\n");
        TestManager cm = new TestManager();
        cm.reload();

        write("perms.conf", "login_prompt b\nno_such_directive x\n");
        String note = cm.reload();
        assertEquals("b", cm.getLoginPrompt());
        assertTrue(note.contains("1 unknown directive"), note);
    }

    @Test
    void switchingBetweenPermsConfAndDistIsReported() throws IOException {
        write("perms.conf.dist", "login_prompt d\n");
        TestManager cm = new TestManager();
        assertNull(cm.reload());
        assertNull(cm.reload());   // same file again: nothing to say

        write("perms.conf", "login_prompt c\n");
        String toConf = cm.reload();
        assertTrue(toConf.contains("perms.conf instead of perms.conf.dist"), toConf);

        Files.delete(dir.resolve("perms.conf"));
        String toDist = cm.reload();
        assertTrue(toDist.contains("perms.conf.dist instead of perms.conf"), toDist);
        assertEquals("d", cm.getLoginPrompt());
    }

    @Test
    void masterConfIsAppliedEvenWhenPermsAreRejected() throws IOException {
        write("perms.conf", "login_prompt ok\n");
        TestManager cm = new TestManager();
        cm.reload();

        cm.main = new Properties();
        cm.main.setProperty("default.pre.user", "changed");
        write("perms.conf", "max_users x y\n");
        assertThrows(ConfigManager.ReloadFailedException.class, cm::reload);
        assertEquals("changed", cm.getDefaultPreUser());
        assertEquals("ok", cm.getLoginPrompt());
    }
}
