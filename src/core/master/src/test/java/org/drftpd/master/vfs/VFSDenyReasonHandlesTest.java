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
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.StandardCommandManager;
import org.drftpd.master.tests.DummySlaveManager;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.perms.PathPermissionDeniedException;
import org.drftpd.master.vfs.perms.VFSPermissions;
import org.drftpd.master.vfs.perms.VFSPermissionsCharacterizationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.FileNotFoundException;

import static org.drftpd.master.vfs.perms.VFSPermissionsCharacterizationTest.installConfig;
import static org.drftpd.master.vfs.perms.VFSPermissionsCharacterizationTest.makeUser;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The VFS calls behind MKD, STOR, DELE, RNTO and SITE WIPE, and the reply Dir / DataConnectionHandler build
 * from their exception with StandardCommandManager.deniedResponse() (issue #59).
 */
public class VFSDenyReasonHandlesTest {

    private static final String DIR = "denyreasontest";
    private static final String BASE = "/" + DIR;

    private VFSPermissions _perms;
    private VirtualFileSystemDirectory _root;
    private User _user;
    private User _siteop;

    @BeforeEach
    void setUp() throws Exception {
        _perms = new VFSPermissions();
        installConfig(_perms).setSlaveManager(new DummySlaveManager() {
            @Override
            public void deleteOnAllSlaves(DirectoryHandle directory) {
                // nothing to delete on fake slaves
            }
        });
        _root = VirtualFileSystem.getVirtualFileSystem().getRoot();
        cleanUp();
        _root.createDirectory(DIR, "drftpd", "drftpd");
        _user = makeUser("joe", "users");
        _siteop = makeUser("op", "siteop");
    }

    @AfterEach
    void cleanUp() {
        try {
            _root.getInodeByName(DIR).delete();
        } catch (FileNotFoundException ignored) {
        }
    }

    private void line(String line) {
        VFSPermissionsCharacterizationTest.line(_perms, line);
    }

    private VirtualFileSystemDirectory base() throws FileNotFoundException {
        return (VirtualFileSystemDirectory) _root.getInodeByName(DIR);
    }

    private static String reply530(Exception e) {
        CommandResponse r = StandardCommandManager.deniedResponse("RESPONSE_530_ACCESS_DENIED", e);
        assertEquals(530, r.getCode());
        return r.getMessage();
    }

    @Test
    public void testMkdWithAndWithoutReason() {
        line("makedirex german !* reason=\"German releases are not allowed here\"");
        line("makedirex french !*");
        line("makedir * *");
        DirectoryHandle dir = new DirectoryHandle(BASE);
        PathPermissionDeniedException e = assertThrows(PathPermissionDeniedException.class,
                () -> dir.createDirectory(_user, "Some.German-GRP"));
        assertEquals("Access denied: German releases are not allowed here", reply530(e));
        PermissionDeniedException plain = assertThrows(PermissionDeniedException.class,
                () -> dir.createDirectory(_user, "Some.French-GRP"));
        assertEquals("Access denied", reply530(plain));
    }

    @Test
    public void testStorWithReason() {
        line("uploadex \\.url$ !* reason=\"No .url files\"");
        PathPermissionDeniedException e = assertThrows(PathPermissionDeniedException.class,
                () -> new DirectoryHandle(BASE).createFile(_user, "x.url", null));
        assertEquals("Access denied: No .url files", reply530(e));
    }

    @Test
    public void testDeleAndDeleteownWithReason() throws Exception {
        base().createFile("other.rar", "someone", "drftpd", "slaveA", 1L);
        base().createFile("own.rar", "joe", "drftpd", "slaveA", 1L);
        line("delete * =siteop reason=\"Only siteops delete\"");
        line("deleteown * !* reason=Nope");
        PathPermissionDeniedException e = assertThrows(PathPermissionDeniedException.class,
                () -> new FileHandle(BASE + "/other.rar").delete(_user));
        assertEquals("Access denied: Only siteops delete", reply530(e));
        e = assertThrows(PathPermissionDeniedException.class,
                () -> new FileHandle(BASE + "/own.rar").delete(_user));
        assertEquals("Access denied: Nope", reply530(e));
    }

    @Test
    public void testRntoWithReason() throws Exception {
        base().createFile("a.rar", "someone", "drftpd", "slaveA", 1L);
        line("rename * =siteop reason=\"No renames here\"");
        PathPermissionDeniedException e = assertThrows(PathPermissionDeniedException.class,
                () -> new FileHandle(BASE + "/a.rar").renameTo(_user, new FileHandle(BASE + "/b.rar")));
        assertEquals("Access denied: No renames here", reply530(e));
    }

    @Test
    public void testPrivpathWithReasonStillNotFound() {
        line("privpath " + BASE + "/hidden/* =siteop reason=\"Secret area\"");
        line("makedir * *");
        FileNotFoundException e = assertThrows(FileNotFoundException.class,
                () -> new DirectoryHandle(BASE + "/hidden").createDirectory(_user, "x"));
        assertFalse(e.getMessage().contains("Secret"));
    }

    @Test
    public void testWipeSubtreeCarriesNoReason() throws Exception {
        base().createDirectory("Sub", "drftpd", "drftpd");
        line("wipe " + BASE + "/Sub/ !* reason=\"Protected dir\"");
        PermissionDeniedException e = assertThrows(PermissionDeniedException.class,
                () -> new DirectoryHandle(BASE).checkWipeSubtreePermission(_siteop));
        assertFalse(e instanceof PathPermissionDeniedException);
        CommandResponse r = StandardCommandManager.deniedResponse("RESPONSE_550_REQUESTED_ACTION_NOT_TAKEN", e);
        assertEquals(StandardCommandManager.genericResponse("RESPONSE_550_REQUESTED_ACTION_NOT_TAKEN").getMessage(),
                r.getMessage());
        // wiping the protected dir itself shows the reason
        PathPermissionDeniedException direct = assertThrows(PathPermissionDeniedException.class,
                () -> new DirectoryHandle(BASE + "/Sub").checkWipePermission(_siteop));
        CommandResponse r2 = StandardCommandManager.deniedResponse("RESPONSE_550_REQUESTED_ACTION_NOT_TAKEN", direct);
        assertEquals(550, r2.getCode());
        assertEquals("Access denied: Protected dir", r2.getMessage());
    }
}
