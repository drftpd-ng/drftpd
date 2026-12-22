/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */
package org.drftpd.zipscript.master;

import org.drftpd.common.io.PermissionDeniedException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.VirtualFileSystem;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SITE RESCAN used deleteUnchecked / renameToUnchecked, so any user could delete (or rename) the files of
 * others, hidden ones included. It must go through the permission checked VFS calls (delete / deleteown, rename,
 * privpath) and leave the file alone when the user is not allowed.
 * The VFS permission rules themselves are core code, here a FileHandle records which kind of call was made and
 * can refuse like perms.conf would.
 */
public class RescanAccessTest {

    /** The fake files below ignore the user, the real permission rules are core code. */
    private static final User USER = null;

    @BeforeAll
    static void setUp() {
        // Initializes the on-disk VFS under ./userdata (renaming checks that the .bad target does not exist)
        VirtualFileSystem.getVirtualFileSystem();
    }

    @AfterAll
    static void tearDown() throws IOException {
        Path userdata = new File("userdata").toPath();
        if (Files.exists(userdata)) {
            try (Stream<Path> paths = Files.walk(userdata)) {
                paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
    }

    /** A file that records calls and refuses the checked ones when denied is true. */
    private static class FakeFile extends FileHandle {
        final List<String> calls = new ArrayList<>();
        final boolean denied;
        final long size;

        FakeFile(String path, long size, boolean denied) {
            super(path);
            this.size = size;
            this.denied = denied;
        }

        @Override
        public long getSize() {
            return size;
        }

        @Override
        public void delete(User user) throws PermissionDeniedException {
            calls.add("delete");
            if (denied) {
                throw new PermissionDeniedException("no");
            }
        }

        @Override
        public void deleteUnchecked() {
            calls.add("deleteUnchecked");
        }

        @Override
        public void renameTo(User user, org.drftpd.master.vfs.InodeHandle to) throws PermissionDeniedException {
            calls.add("renameTo");
            if (denied) {
                throw new PermissionDeniedException("no");
            }
        }

        @Override
        public void renameToUnchecked(org.drftpd.master.vfs.InodeHandle to) {
            calls.add("renameToUnchecked");
        }
    }

    @Test
    public void testBadCrcOfAnotherUserIsKept() {
        FakeFile file = new FakeFile("/RescanAccessTest/other.r00", 1000L, true);
        String status = ZipscriptCommands.checkSingleFile(null, USER, "other.r00", file,
                0x11111111L, 0x22222222L, true, true, false, false);
        assertEquals(List.of("delete"), file.calls, "must go through the permission checked delete only");
        assertTrue(status.startsWith("FAILED - checksum mismatch"), status);
        assertTrue(status.contains("not deleted"), status);
    }

    @Test
    public void testZeroByteOfAnotherUserIsKept() {
        FakeFile file = new FakeFile("/RescanAccessTest/empty.r01", 0L, true);
        String status = ZipscriptCommands.checkSingleFile(null, USER, "empty.r01", file,
                0x11111111L, 0L, true, true, false, false);
        assertEquals(List.of("delete"), file.calls);
        assertTrue(status.startsWith("ZEROBYTE"), status);
        assertTrue(status.contains("not deleted"), status);
        assertFalse(status.contains("- deleted"), status);
    }

    @Test
    public void testAllowedUserStillDeletes() {
        FakeFile bad = new FakeFile("/RescanAccessTest/mine.r00", 1000L, false);
        String status = ZipscriptCommands.checkSingleFile(null, USER, "mine.r00", bad,
                0x11111111L, 0x22222222L, true, true, false, false);
        assertEquals(List.of("delete"), bad.calls);
        assertEquals("FAILED - checksum mismatch", status);

        FakeFile empty = new FakeFile("/RescanAccessTest/mine.r01", 0L, false);
        status = ZipscriptCommands.checkSingleFile(null, USER, "mine.r01", empty,
                0x11111111L, 0L, true, true, false, false);
        assertEquals(List.of("delete"), empty.calls);
        assertEquals("ZEROBYTE - deleted", status);
    }

    @Test
    public void testDeleteOptionsOffLeavesTheFileAlone() {
        FakeFile file = new FakeFile("/RescanAccessTest/x.r00", 1000L, false);
        ZipscriptCommands.checkSingleFile(null, USER, "x.r00", file,
                0x11111111L, 0x22222222L, false, false, false, false);
        assertTrue(file.calls.isEmpty());
    }

    @Test
    public void testMarkBadRenameIsPermissionChecked() {
        FakeFile denied = new FakeFile("/RescanAccessTest/y.r00", 1000L, true);
        String status = ZipscriptCommands.checkSingleFile(null, USER, "y.r00", denied,
                0x11111111L, 0x22222222L, true, true, true, false);
        assertEquals(List.of("renameTo"), denied.calls);
        assertTrue(status.contains("not renamed"), status);

        FakeFile allowed = new FakeFile("/RescanAccessTest/z.r00", 1000L, false);
        status = ZipscriptCommands.checkSingleFile(null, USER, "z.r00", allowed,
                0x11111111L, 0x22222222L, true, true, true, false);
        assertEquals(List.of("renameTo"), allowed.calls);
        assertTrue(status.contains("renamed to z.r00.bad"), status);
    }

    @Test
    public void testNoUserSeesNothing() {
        assertFalse(RescanAccess.isVisible(new FileHandle("/RescanAccessTest/a"), null));
    }

    @Test
    public void testDeleteAsReportsMissingFile() {
        FileHandle file = new FileHandle("/RescanAccessTest/gone") {
            @Override
            public void delete(User user) throws FileNotFoundException {
                throw new FileNotFoundException("gone");
            }
        };
        assertThrows(FileNotFoundException.class, () -> RescanAccess.deleteAs(file, USER));
    }
}
