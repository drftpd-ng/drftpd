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
package org.drftpd.master.vfs;

import org.drftpd.common.io.PermissionDeniedException;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.config.PermsOnlyConfigManager;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.tests.DummySlaveManager;
import org.drftpd.master.tests.DummyUser;
import org.drftpd.master.usermanager.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileNotFoundException;
import java.lang.reflect.Field;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RNTO to another directory needs the permission to create the directory (makedir) or file (upload) there, not only
 * the permission to rename it where it was.
 */
public class MoveTargetPermissionTest {

    private static final String BASE = "/MVT";

    @TempDir
    File _tmp;

    private Field _configField;
    private Object _previousConfig;
    private final User _user = new DummyUser("joe");

    @BeforeEach
    void setUp() throws Exception {
        DummyGlobalContext gctx = new DummyGlobalContext();
        gctx.setSlaveManager(new DummySlaveManager() {
            @Override
            public RemoteSlave getRemoteSlave(String name) {
                return new RemoteSlave(name) {
                    @Override
                    public void simpleRename(String from, String toDirPath, String toName) {
                    }
                };
            }

            @Override
            public void renameOnAllSlaves(String fromPath, String toDirPath, String toName) {
            }

            @Override
            public void deleteOnAllSlaves(DirectoryHandle directory) {
            }
        });
        File perms = new File(_tmp, "perms.conf");
        Files.writeString(perms.toPath(), "makedir " + BASE + "/noup/* !*\nmakedir " + BASE + "/fixed/* !*\nmakedir * *\n"
                + "upload " + BASE + "/noup/* !*\nupload * *\nrenameown * *\nrename * !*\n");
        _configField = GlobalContext.class.getDeclaredField("_config");
        _configField.setAccessible(true);
        _previousConfig = _configField.get(gctx);
        PermsOnlyConfigManager config = new PermsOnlyConfigManager(perms);
        _configField.set(gctx, config);
        config.reload();

        DirectoryHandle root = new DirectoryHandle("/");
        deleteIfPresent(root);
        DirectoryHandle base = root.createDirectoryUnchecked(BASE.substring(1), "drftpd", "drftpd");
        for (String name : new String[]{"noup", "ok", "fixed"}) {
            base.createDirectoryUnchecked(name, "drftpd", "drftpd");
        }
        base.createDirectoryUnchecked("Rel", "joe", "drftpd");
        dir("/fixed").createDirectoryUnchecked("Rel", "joe", "drftpd");
        base.createFileUnchecked("a.rar", "joe", "drftpd", new RemoteSlave("slave1"));
        dir("/ok").createLinkUnchecked("tonoup", BASE + "/noup", "drftpd", "drftpd");
    }

    @AfterEach
    void tearDown() throws Exception {
        deleteIfPresent(new DirectoryHandle("/"));
        _configField.set(GlobalContext.getGlobalContext(), _previousConfig);
    }

    private static void deleteIfPresent(DirectoryHandle root) {
        try {
            root.getInodeHandleUnchecked(BASE.substring(1)).deleteUnchecked();
        } catch (FileNotFoundException ignored) {
        }
    }

    private static DirectoryHandle dir(String path) {
        return new DirectoryHandle(BASE + path);
    }

    private static FileHandle file(String path) {
        return new FileHandle(BASE + path);
    }

    private void assertDenied(InodeHandle from, InodeHandle to) {
        assertThrows(PermissionDeniedException.class, () -> from.renameTo(_user, to));
        assertTrue(from.exists());
        assertFalse(to.exists());
    }

    @Test
    public void aDirectoryNeedsMakedirInTheNewPlace() {
        assertDenied(dir("/Rel"), dir("/noup/Rel"));
        assertDenied(dir("/Rel"), dir("/noup/Other"));
        assertDenied(dir("/Rel"), dir("/fixed/Other"));
    }

    @Test
    public void aFileNeedsUploadInTheNewPlace() {
        assertDenied(file("/a.rar"), file("/noup/a.rar"));
    }

    @Test
    public void anotherSpellingOfTheSamePlaceDoesNotHelp() {
        assertThrows(PermissionDeniedException.class, () -> dir("/Rel").renameTo(_user, dir("/NOUP/Rel")));
        assertThrows(PermissionDeniedException.class, () -> dir("/Rel").renameTo(_user, dir("/ok/tonoup/Rel")));
        assertTrue(dir("/Rel").exists());
    }

    @Test
    public void allowedMovesStillWork() throws Exception {
        dir("/Rel").renameTo(_user, dir("/ok/Rel"));
        assertTrue(dir("/ok/Rel").exists());
        file("/a.rar").renameTo(_user, file("/ok/b.rar"));
        assertTrue(file("/ok/b.rar").exists());
        // upload is allowed here, only makedir is not
        file("/ok/b.rar").renameTo(_user, file("/fixed/b.rar"));
        assertTrue(file("/fixed/b.rar").exists());
    }

    @Test
    public void aNewNameInTheSameDirectoryOnlyNeedsRename() throws Exception {
        dir("/fixed/Rel").renameTo(_user, dir("/fixed/Rel2"));
        assertTrue(dir("/fixed/Rel2").exists());
    }
}
