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

import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.tests.DummySlaveManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.FileNotFoundException;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A stored json file that can't be read at the moment (too many open files, a disk error) is not a corrupt one: it
 * must not be deleted, or the directory loses its details and looks empty.
 */
public class VirtualFileSystemUnreadableTest {

    private static final String DIR = "UnreadableTest";

    private VirtualFileSystem _vfs;
    private VirtualFileSystemDirectory _root;
    private File _json;

    @BeforeEach
    void setUp() throws Exception {
        DummyGlobalContext gctx = new DummyGlobalContext();
        gctx.setSlaveManager(new DummySlaveManager() {
            @Override
            public void deleteOnAllSlaves(DirectoryHandle directory) {
                // nothing to delete on fake slaves
            }
        });
        _vfs = VirtualFileSystem.getVirtualFileSystem();
        _root = _vfs.getRoot();
        deleteIfPresent();
        _root.createDirectory(DIR, "bob", "friends");
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) _root.getInodeByName(DIR);
        dir.createFile("a.rar", "bob", "friends", "slaveA", 100L);
        dir.writeToDisk();
        dir.getInodeByName("a.rar").writeToDisk();
        _json = new File(VirtualFileSystem.fileSystemPath + "/" + DIR, VirtualFileSystem.dirName);
        assertTrue(_json.isFile());
    }

    @AfterEach
    void tearDown() {
        deleteIfPresent();
    }

    private void deleteIfPresent() {
        try {
            _root.getInodeByName(DIR).delete();
        } catch (FileNotFoundException ignored) {
        }
    }

    @Test
    void anUnreadableFileIsLeftAlone() throws Exception {
        // a directory can't be opened as a file, not even by root: the same error as too many open files
        File backup = new File(_json.getParentFile().getParentFile(), "UnreadableTest.backup");
        Files.move(_json.toPath(), backup.toPath());
        assertTrue(_json.mkdir());

        assertThrows(UnreadableInodeException.class, () -> _vfs.loadInode("/" + DIR));
        assertTrue(_json.isDirectory(), "the file that could not be read was replaced");
        assertTrue(_root.getInodeNames().contains(DIR));

        // it can be read again
        assertTrue(_json.delete());
        Files.move(backup.toPath(), _json.toPath());
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) _vfs.loadInode("/" + DIR);
        assertEquals("bob", dir.getUsername());
        assertTrue(dir.getInodeNames().contains("a.rar"));
    }

    @Test
    void aCorruptFileIsStillReplacedAndTheContentStays() throws Exception {
        Files.writeString(_json.toPath(), "{ not json");
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) _vfs.loadInode("/" + DIR);
        assertEquals("drftpd", dir.getUsername());
        assertTrue(dir.getInodeNames().contains("a.rar"));
    }

    @Test
    void aCorruptFileEntryIsStillRemoved() throws Exception {
        File file = new File(_json.getParentFile(), "a.rar");
        Files.writeString(file.toPath(), "{ not json");
        assertThrows(FileNotFoundException.class, () -> _vfs.loadInode("/" + DIR + "/a.rar"));
        assertFalse(file.exists());
    }

    @Test
    void aMissingEntryIsNotFound() {
        FileNotFoundException e = assertThrows(FileNotFoundException.class, () -> _vfs.loadInode("/" + DIR + "/no"));
        assertFalse(e instanceof UnreadableInodeException);
    }
}
