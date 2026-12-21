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
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * getFiles(user) and getSortedFiles(user) are documented to check hidden paths: a file hidden by privpath must not
 * be listed, and the sorted variant must be sorted. Both used to return every file of the directory, unsorted.
 */
public class HiddenFilesListingTest {

    private static final String BASE = "/HFL";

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
        // only the user "nobody" sees the secret file
        Files.writeString(perms.toPath(), "privpath " + BASE + "/secret.nfo -nobody\n");
        _configField = GlobalContext.class.getDeclaredField("_config");
        _configField.setAccessible(true);
        _previousConfig = _configField.get(gctx);
        PermsOnlyConfigManager config = new PermsOnlyConfigManager(perms);
        _configField.set(gctx, config);
        config.reload();

        DirectoryHandle root = new DirectoryHandle("/");
        deleteIfPresent(root);
        _base = root.createDirectoryUnchecked(BASE.substring(1), "drftpd", "drftpd");
        RemoteSlave slave = new RemoteSlave("slave1");
        for (String name : new String[]{"c.rar", "secret.nfo", "A.rar", "b.rar"}) {
            _base.createFileUnchecked(name, "drftpd", "drftpd", slave);
        }
        _base.createDirectoryUnchecked("sub", "drftpd", "drftpd");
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

    private static List<String> names(Iterable<FileHandle> files) {
        List<String> names = new ArrayList<>();
        files.forEach(f -> names.add(f.getName()));
        return names;
    }

    @Test
    public void hiddenFileIsNotListed() throws Exception {
        assertFalse(names(_base.getFiles(_user)).contains("secret.nfo"));
        assertFalse(names(_base.getSortedFiles(_user)).contains("secret.nfo"));
    }

    @Test
    public void sortedFilesAreSorted() throws Exception {
        assertEquals(List.of("A.rar", "b.rar", "c.rar"), names(_base.getSortedFiles(_user)));
    }

    @Test
    public void uncheckedListingsStillHaveEverything() throws Exception {
        assertEquals(List.of("A.rar", "b.rar", "c.rar", "secret.nfo"), names(_base.getSortedFilesUnchecked()));
        assertEquals(4, _base.getFilesUnchecked().size());
    }

    @Test
    public void hiddenFileIsNotFoundByName() throws Exception {
        assertEquals("A.rar", _base.getFile("A.rar", _user).getName());
        // RETR, PRET RETR and XCRC
        assertThrows(FileNotFoundException.class, () -> _base.getFile("secret.nfo", _user));
        // MLST, SIZE and MDTM
        assertThrows(FileNotFoundException.class, () -> _base.getInodeHandle("secret.nfo", _user));
        // the rule names this user
        assertEquals("secret.nfo", _base.getFile("secret.nfo", new DummyUser("nobody")).getName());
        assertEquals("secret.nfo", _base.getFileUnchecked("secret.nfo").getName());
    }

    @Test
    public void hiddenFileIsNotFoundThroughALink() throws Exception {
        _base.createLinkUnchecked("lnk", BASE + "/secret.nfo", "drftpd", "drftpd");
        assertThrows(FileNotFoundException.class, () -> _base.getFile("lnk", _user));
        LinkHandle link = _base.getLinkUnchecked("lnk");
        assertThrows(FileNotFoundException.class, () -> link.getTargetFile(_user));
        assertEquals("secret.nfo", link.getTargetFile(new DummyUser("nobody")).getName());
    }
}
