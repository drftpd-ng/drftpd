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
package org.drftpd.statistics.master;

import org.drftpd.common.extensibility.PluginInterface;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.dir.Dir;
import org.drftpd.master.commands.nuke.metadata.NukeData;
import org.drftpd.master.network.Session;
import org.drftpd.master.protocol.MasterProtocolCentral;
import org.drftpd.master.slavemanagement.SlaveManager;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** DELE takes back the credits and stats of the uploader, but not in a nuked release: the nuke did that already. */
public class DeleInNukedReleaseTest {

    private static final String BASE = "/DeleNukedTest";

    private final List<String> _revoked = new ArrayList<>();
    private DirectoryHandle _base;

    @BeforeEach
    void setUp() throws Exception {
        new TestContext(new StatsManager() {
            @Override
            public void revokeUpload(DirectoryHandle dir, String userName, long fileSize, long xferTime,
                                     long uploadTime) {
                _revoked.add(dir.getPath() + " " + userName + " " + fileSize);
            }
        });
        deleteBase();
        _base = new DirectoryHandle("/").createDirectoryUnchecked(BASE.substring(1), "drftpd", "drftpd");
    }

    @AfterEach
    void deleteBase() {
        try {
            new DirectoryHandle("/").getInodeHandleUnchecked(BASE.substring(1)).deleteUnchecked();
        } catch (FileNotFoundException ignored) {
        }
    }

    private void deleted(DirectoryHandle dir) {
        CommandResponse response = new CommandResponse(250, "Requested file action okay, completed.");
        response.setObject(Dir.ISFILE, true);
        response.setObject(Dir.DIRECTORY, dir);
        response.setObject(Dir.USERNAME, "racer");
        response.setObject(Dir.FILESIZE, 1000L);
        response.setObject(Dir.XFERTIME, 250L);
        response.setObject(Dir.LASTMODIFIED, 1_600_000_000_000L);
        new StatsPostHook().doDELEPostHook(
                new CommandRequest("DELE", "a.rar", dir, "op", new FakeSession(), new Properties()), response);
    }

    @Test
    void aNukedReleaseAndItsSubdirectoriesTakeNothingBack() throws Exception {
        DirectoryHandle release = _base.createDirectoryUnchecked("[NUKED]-rel", "drftpd", "drftpd");
        DirectoryHandle cd1 = release.createDirectoryUnchecked("CD1", "drftpd", "drftpd");
        release.addPluginMetaData(NukeData.NUKEDATA, new NukeData());

        deleted(release);
        deleted(cd1);

        assertEquals(List.of(), _revoked);
    }

    @Test
    void otherDirectoriesTakeTheUploadBack() throws Exception {
        DirectoryHandle release = _base.createDirectoryUnchecked("rel", "drftpd", "drftpd");
        // anybody can create a directory with that name
        DirectoryHandle fake = _base.createDirectoryUnchecked("[NUKED]-fake", "racer", "drftpd");

        deleted(release);
        deleted(fake);
        deleted(new DirectoryHandle(BASE + "/gone"));

        assertEquals(List.of(BASE + "/rel racer 1000", BASE + "/[NUKED]-fake racer 1000",
                BASE + "/gone racer 1000"), _revoked);
    }

    private static class TestContext extends GlobalContext {
        private final StatsManager _stats;

        TestContext(StatsManager stats) {
            _gctx = this;
            _stats = stats;
            _slaveManager = new FakeSlaveManager();
        }

        @Override
        public List<PluginInterface> getPlugins() {
            return List.of(_stats);
        }
    }

    private static class FakeSession extends Session {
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
    }

    private static class FakeSlaveManager extends SlaveManager {
        FakeSlaveManager() {
            super("Test Framework");
            _central = new MasterProtocolCentral();
        }

        @Override
        public void deleteOnAllSlaves(DirectoryHandle directory) {
            // no slaves here
        }
    }
}
