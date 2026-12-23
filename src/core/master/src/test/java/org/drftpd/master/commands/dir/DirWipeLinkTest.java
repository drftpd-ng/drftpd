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
package org.drftpd.master.commands.dir;

import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.config.ConfigInterface;
import org.drftpd.master.config.PermsOnlyConfigManager;
import org.drftpd.master.network.Session;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.tests.DummySlaveManager;
import org.drftpd.master.tests.DummyUser;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileNotFoundException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SITE WIPE on a link wipes the link target: the non-recursive "directory not empty" check must apply to that
 * target (it used to run on the link, which is never a directory, so the whole target tree went), the link must
 * only go once the target is gone, and a dangling link must be wipeable.
 */
public class DirWipeLinkTest {

    private static final String BASE = "/WipeLinkTest";

    @TempDir
    File _tmp;

    private Field _configField;
    private Object _previousConfig;
    private DirectoryHandle _base;
    private Session _session;
    private final User _user = new DummyUser("op");

    @BeforeEach
    void setUp() throws Exception {
        DummyGlobalContext gctx = new DummyGlobalContext();
        gctx.setSlaveManager(new DummySlaveManager() {
            @Override
            public void deleteOnAllSlaves(DirectoryHandle directory) {
                // nothing to delete on fake slaves
            }
        });
        File perms = new File(_tmp, "perms.conf");
        // everyone may delete, except below /WipeLinkTest/locked
        Files.writeString(perms.toPath(), "delete " + BASE + "/locked* !*\ndelete * *\n");
        _configField = GlobalContext.class.getDeclaredField("_config");
        _configField.setAccessible(true);
        _previousConfig = _configField.get(gctx);
        PermsOnlyConfigManager config = new PermsOnlyConfigManager(perms);
        _configField.set(gctx, config);
        config.reload();

        DirectoryHandle root = new DirectoryHandle("/");
        deleteIfPresent(root);
        root.createDirectoryUnchecked(BASE.substring(1), "drftpd", "drftpd");
        _base = new DirectoryHandle(BASE);

        _session = new Session() {
            @Override
            public User getUserNull(String user) {
                return _user;
            }

            @Override
            public boolean isSecure() {
                return false;
            }

            @Override
            public void printOutput(Object o) {
            }

            @Override
            public void printOutput(int code, Object o) {
            }
        };
    }

    @AfterEach
    void tearDown() throws Exception {
        deleteIfPresent(new DirectoryHandle("/"));
        _configField.set(GlobalContext.getGlobalContext(), (ConfigInterface) _previousConfig);
    }

    private static void deleteIfPresent(DirectoryHandle root) {
        try {
            root.getInodeHandleUnchecked(BASE.substring(1)).deleteUnchecked();
        } catch (FileNotFoundException ignored) {
        }
    }

    private DirectoryHandle dir(String name) throws Exception {
        return _base.createDirectoryUnchecked(name, "drftpd", "drftpd");
    }

    private void link(DirectoryHandle in, String name, String target) throws Exception {
        in.createLinkUnchecked(name, target, "drftpd", "drftpd");
    }

    private int wipe(String argument) {
        CommandRequest request = new CommandRequest("SITE WIPE", argument, _base, "op", _session, new Properties());
        return new Dir().doSITE_WIPE(request).getCode();
    }

    private boolean exists(String path) {
        try {
            _base.getInodeHandleUnchecked(path);
            return true;
        } catch (FileNotFoundException e) {
            return false;
        }
    }

    @Test
    public void linkToNonEmptyDirectoryIsRefusedWithoutRecursive() throws Exception {
        dir("full").createDirectoryUnchecked("sub", "drftpd", "drftpd");
        link(_base, "lnk", BASE + "/full");

        assertEquals(550, wipe("lnk"));
        assertTrue(exists(BASE + "/full/sub"), "the link target was wiped");
        assertTrue(exists(BASE + "/lnk"), "the link was removed");
    }

    @Test
    public void nonEmptyDirectoryIsRefusedWithoutRecursive() throws Exception {
        // unchanged: the check on a plain directory
        dir("full").createDirectoryUnchecked("sub", "drftpd", "drftpd");

        assertEquals(550, wipe("full"));
        assertTrue(exists(BASE + "/full/sub"));
    }

    @Test
    public void linkToEmptyDirectoryWipesTargetAndLink() throws Exception {
        dir("empty");
        link(_base, "lnk", BASE + "/empty");

        assertEquals(200, wipe("lnk"));
        assertFalse(exists(BASE + "/empty"));
        assertFalse(exists(BASE + "/lnk"));
    }

    @Test
    public void recursiveWipeOfLinkWipesTargetTreeAndLink() throws Exception {
        dir("full").createDirectoryUnchecked("sub", "drftpd", "drftpd");
        link(_base, "lnk", BASE + "/full");

        assertEquals(200, wipe("-r lnk"));
        assertFalse(exists(BASE + "/full"));
        assertFalse(exists(BASE + "/lnk"));
    }

    @Test
    public void danglingLinkIsWiped() throws Exception {
        link(_base, "lnk", BASE + "/missing");

        assertEquals(200, wipe("lnk"));
        assertFalse(exists(BASE + "/lnk"));
    }

    @Test
    public void linkStaysWhenTheTargetCannotBeDeleted() throws Exception {
        dir("locked");
        link(_base, "lnk", BASE + "/locked");

        assertEquals(550, wipe("lnk"));
        assertTrue(exists(BASE + "/locked"));
        assertTrue(exists(BASE + "/lnk"), "the link was removed although its target was not wiped");
    }

    @Test
    public void nothingIsWipedWhenTheLinkCannotBeDeleted() throws Exception {
        dir("target");
        // the link sits below /WipeLinkTest/locked*, where nobody may delete
        DirectoryHandle lockedLinks = dir("lockedlinks");
        link(lockedLinks, "lnk", BASE + "/target");

        assertEquals(550, wipe("lockedlinks/lnk"));
        assertTrue(exists(BASE + "/target"), "the target was wiped although its link could not be deleted");
        assertTrue(exists(BASE + "/lockedlinks/lnk"));
    }

    @Test
    public void recursiveWipeOfLinkInsideItsOwnTarget() throws Exception {
        DirectoryHandle self = dir("self");
        link(self, "me", BASE + "/self");

        assertEquals(200, wipe("-r self/me"));
        assertFalse(exists(BASE + "/self"));
    }
}
