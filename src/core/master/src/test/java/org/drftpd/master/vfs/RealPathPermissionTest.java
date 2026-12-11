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

import org.drftpd.master.GlobalContext;
import org.drftpd.master.config.ConfigInterface;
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
 * Permission checks on a path typed by a user (download before RETR, upload before STOR...) are made on
 * getNonExistentFileHandle(argument). The VFS resolves "..", looks names up without case and follows links inside
 * a path, while perms.conf globs match the path with case: the checked path must be the real one, or
 * "/RPT/pub/../vip/file" downloads a file "download /RPT/vip/* !*" denies.
 */
public class RealPathPermissionTest {

    private static final String BASE = "/RPT";

    @TempDir
    File _tmp;

    private Field _configField;
    private Object _previousConfig;
    private DirectoryHandle _base;
    private final User _user = new DummyUser("joe");

    @BeforeEach
    void setUp() throws Exception {
        DummyGlobalContext gctx = new DummyGlobalContext();
        gctx.setSlaveManager(new DummySlaveManager() {
            @Override
            public void deleteOnAllSlaves(DirectoryHandle directory) {
            }
        });
        File perms = new File(_tmp, "perms.conf");
        Files.writeString(perms.toPath(), "download " + BASE + "/vip/* !*\ndownload * *\nupload " + BASE + "/vip/* !*\nupload * *\n");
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
        _base.createDirectoryUnchecked("pub", "drftpd", "drftpd");
        DirectoryHandle vip = _base.createDirectoryUnchecked("vip", "drftpd", "drftpd");
        vip.createFileUnchecked("Secret.bin", "drftpd", "drftpd", new RemoteSlave("slave1"));
        new DirectoryHandle(BASE + "/pub").createLinkUnchecked("tovip", BASE + "/vip", "drftpd", "drftpd");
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

    private String checked(DirectoryHandle cwd, String argument) {
        return cwd.getNonExistentFileHandle(argument).getPath();
    }

    private boolean mayDownload(DirectoryHandle cwd, String argument) {
        return GlobalContext.getConfig().getVFSPermissions().checkPathPermission("download", _user, cwd.getNonExistentFileHandle(argument));
    }

    private boolean mayUpload(DirectoryHandle cwd, String argument) {
        return GlobalContext.getConfig().getVFSPermissions().checkPathPermission("upload", _user, cwd.getNonExistentFileHandle(argument));
    }

    // --- the bypasses

    @Test
    public void dotDotIsResolved() {
        assertEquals(BASE + "/vip/Secret.bin", checked(_base, BASE + "/pub/../vip/Secret.bin"));
        assertFalse(mayDownload(_base, BASE + "/pub/../vip/Secret.bin"));
        assertFalse(mayDownload(new DirectoryHandle(BASE + "/pub"), "../vip/Secret.bin"));
    }

    @Test
    public void caseIsTheStoredOne() {
        assertEquals(BASE + "/vip/Secret.bin", checked(_base, BASE + "/VIP/SECRET.BIN"));
        assertFalse(mayDownload(_base, BASE + "/VIP/secret.bin"));
        assertFalse(mayDownload(_base, "Vip/Secret.bin"));
    }

    @Test
    public void linksInsideThePathAreFollowed() {
        assertEquals(BASE + "/vip/Secret.bin", checked(_base, BASE + "/pub/tovip/Secret.bin"));
        assertFalse(mayDownload(new DirectoryHandle(BASE + "/pub"), "tovip/Secret.bin"));
    }

    @Test
    public void uploadsUnderARealParentAreChecked() {
        assertEquals(BASE + "/vip/new.rar", checked(_base, BASE + "/pub/../VIP/new.rar"));
        assertFalse(mayUpload(_base, BASE + "/pub/../VIP/new.rar"));
        assertFalse(mayUpload(new DirectoryHandle(BASE + "/pub"), "tovip/new.rar"));
    }

    // --- unchanged

    @Test
    public void normalPathsAreUnchanged() {
        assertEquals(BASE + "/vip/Secret.bin", checked(_base, BASE + "/vip/Secret.bin"));
        assertEquals(BASE + "/pub/new.rar", checked(_base, "pub/new.rar"));
        assertEquals(BASE + "/pub/new.rar", checked(new DirectoryHandle(BASE + "/pub"), "new.rar"));
        assertTrue(mayDownload(_base, "pub/new.rar"));
        assertTrue(mayUpload(new DirectoryHandle(BASE + "/pub"), "new.rar"));
        assertFalse(mayDownload(_base, BASE + "/vip/Secret.bin"));
    }

    /** A relative name from the root used to give "//new.rar" */
    @Test
    public void relativeNameAtTheRootHasOneSlash() {
        assertEquals("/new.rar", checked(new DirectoryHandle("/"), "new.rar"));
    }

    @Test
    public void missingParentsAreOnlyNormalized() {
        assertEquals(BASE + "/nosuch/y", checked(_base, BASE + "/nosuch/x/../y"));
        assertEquals(BASE + "/nosuch/y", checked(_base, BASE + "//nosuch/./y"));
    }

    @Test
    public void dotDotStopsAtTheRoot() {
        assertEquals(BASE + "/pub/new.rar", checked(new DirectoryHandle("/"), "../../" + BASE.substring(1) + "/pub/new.rar"));
        assertEquals("/nosuch/a", checked(new DirectoryHandle("/"), "/nosuch/x/../a/."));
    }
}
