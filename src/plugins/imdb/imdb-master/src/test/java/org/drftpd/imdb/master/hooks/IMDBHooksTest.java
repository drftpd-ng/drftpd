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
package org.drftpd.imdb.master.hooks;

import org.apache.commons.io.FileUtils;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.imdb.common.IMDBInfo;
import org.drftpd.imdb.master.IMDBConfig;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.VirtualFileSystem;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IMDBHooksTest {
    private static final DirectoryHandle ROOT = new DirectoryHandle("/");

    @BeforeAll
    static void setUp() {
        VirtualFileSystem.getVirtualFileSystem();
        // imdb.conf without any search.* key: the feature is off
        IMDBConfig.createForTesting(new Properties());
    }

    @AfterAll
    static void tearDown() throws Exception {
        // Deleting through the handles needs a slave manager; the test directories are only on disk here
        FileUtils.deleteDirectory(new File("userdata"));
    }

    private static DirectoryHandle dir(String name) throws Exception {
        return ROOT.createDirectoryUnchecked(name, "drftpd", "drftpd");
    }

    private static IMDBInfo info(String source) {
        IMDBInfo info = new IMDBInfo();
        info.setURL("https://imdb.com/title/tt0000001");
        info.setSource(source);
        info.setMovieFound(true);
        return info;
    }

    @Test
    void featureOffByDefault() {
        assertFalse(IMDBConfig.getInstance().getSearchConfig().isEnabled());
        assertNull(IMDBConfig.getInstance().getNameSearch());
    }

    @Test
    void mkdDoesNothingWhenOff() throws Exception {
        DirectoryHandle root = new DirectoryHandle("/");
        dir("Off.Movie.2020.1080p.BluRay.x264-GRP");
        new IMDBPostHook().searchOnMKD(new CommandRequest("Off.Movie.2020.1080p.BluRay.x264-GRP", "MKD", root, "u"),
                new CommandResponse(257));
        assertEquals(0, IMDBConfig.getInstance().getQueueSize());
    }

    @Test
    void noNameSearchIsQueuedWhenOff() throws Exception {
        // Used by the PRE hook and after an NFO without a link: false means the 4.x path runs
        DirectoryHandle d = dir("Off.Pre.2020.1080p.BluRay.x264-GRP");
        assertFalse(IMDBConfig.getInstance().queueNameSearch(d, true));
        assertEquals(0, IMDBConfig.getInstance().getQueueSize());
    }

    @Test
    void deletingTheNfoRemovesNfoData() throws Exception {
        DirectoryHandle d = dir("Cleanup.Nfo.2020.1080p.BluRay.x264-GRP");
        d.addPluginMetaData(IMDBInfo.IMDBINFO, info(null));
        new IMDBPostHook().cleanup(new CommandRequest("release.NFO", "DELE", d, "u"), new CommandResponse(250));
        assertThrows(KeyNotFoundException.class, () -> d.getPluginMetaData(IMDBInfo.IMDBINFO));
    }

    @Test
    void deletingTheNfoKeepsSearchData() throws Exception {
        DirectoryHandle d = dir("Cleanup.Search.2020.1080p.BluRay.x264-GRP");
        d.addPluginMetaData(IMDBInfo.IMDBINFO, info(IMDBInfo.SOURCE_SEARCH));
        new IMDBPostHook().cleanup(new CommandRequest("release.nfo", "DELE", d, "u"), new CommandResponse(250));
        IMDBInfo kept = d.getPluginMetaData(IMDBInfo.IMDBINFO);
        assertTrue(kept.isFromSearch());
    }

    @Test
    void cleanupIgnoresOtherFilesAndFailures() throws Exception {
        DirectoryHandle d = dir("Cleanup.Other.2020.1080p.BluRay.x264-GRP");
        d.addPluginMetaData(IMDBInfo.IMDBINFO, info(null));
        new IMDBPostHook().cleanup(new CommandRequest("imdb.nfo", "DELE", d, "u"), new CommandResponse(250));
        new IMDBPostHook().cleanup(new CommandRequest("file.rar", "DELE", d, "u"), new CommandResponse(250));
        new IMDBPostHook().cleanup(new CommandRequest("release.nfo", "DELE", d, "u"), new CommandResponse(550));
        IMDBInfo kept = d.getPluginMetaData(IMDBInfo.IMDBINFO);
        assertFalse(kept.isFromSearch());
    }
}
