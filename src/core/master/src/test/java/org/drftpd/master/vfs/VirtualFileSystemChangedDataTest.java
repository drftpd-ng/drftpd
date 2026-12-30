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

import org.drftpd.master.tests.ChangingMap;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.tests.DummySlaveManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.FileNotFoundException;

import static org.junit.jupiter.api.Assertions.*;

/** Data added to a directory while it is saved must not stop the save: that only left an error in the log. */
public class VirtualFileSystemChangedDataTest {

    private static final String DIR = "ChangedDataTest";

    private VirtualFileSystemDirectory _root;
    private VirtualFileSystemDirectory _dir;
    private File _json;
    private final ChangingMap _data = new ChangingMap();

    @BeforeEach
    void setUp() throws Exception {
        DummyGlobalContext gctx = new DummyGlobalContext();
        gctx.setSlaveManager(new DummySlaveManager() {
            @Override
            public void deleteOnAllSlaves(DirectoryHandle directory) {
                // nothing to delete on fake slaves
            }
        });
        _root = VirtualFileSystem.getVirtualFileSystem().getRoot();
        deleteIfPresent();
        _root.createDirectory(DIR, "bob", "friends");
        _dir = (VirtualFileSystemDirectory) _root.getInodeByName(DIR);
        _json = new File(VirtualFileSystem.fileSystemPath + "/" + DIR, VirtualFileSystem.dirName);
        assertTrue(!_json.exists() || _json.delete());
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

    private void save() throws Exception {
        _data.changeWhenReadBy(Thread.currentThread());
        _dir.writeToDisk();
        _data.checkChanges();
        assertTrue(_json.length() > 0, "the directory was not saved");
    }

    @Test
    void keyedMap() throws Exception {
        _dir.setKeyedMap(_data);
        save();
    }

    @Test
    void pluginMap() throws Exception {
        _dir.setPluginMap(_data);
        save();
    }
}
