/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 3
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.imdb.master.hooks;

import org.apache.commons.io.FileUtils;
import org.drftpd.imdb.master.IMDBConfig;
import org.drftpd.imdb.master.IMDBPrintThread;
import org.drftpd.imdb.master.IMDBQueueItem;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.sections.def.SectionManager;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.VirtualFileSystem;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An NFO is queued when its file is created, before its data arrives. It must be queued again when
 * the upload is done, or an NFO that was read while still empty is never looked up.
 */
class IMDBUploadedNfoTest {
    private static final String RELEASE = "/MOVIES/Some.Movie.2020.1080p.BluRay.x264-GRP";

    /** Installs a global context with the default section manager, as on a real site. */
    private static class TestContext extends GlobalContext {
        TestContext() {
            _gctx = this;
            _sectionManager = new SectionManager();
        }

        static void reset() {
            _gctx = null;
        }
    }

    private IMDBConfig _config;

    @BeforeAll
    static void createDirectories() throws Exception {
        VirtualFileSystem.getVirtualFileSystem();
        DirectoryHandle movies = new DirectoryHandle("/").createDirectoryUnchecked("MOVIES", "drftpd", "drftpd");
        movies.createDirectoryUnchecked("Some.Movie.2020.1080p.BluRay.x264-GRP", "drftpd", "drftpd");
        movies.createDirectoryUnchecked("Excluded", "drftpd", "drftpd");
        new DirectoryHandle("/").createDirectoryUnchecked("OTHER", "drftpd", "drftpd");
    }

    @AfterAll
    static void deleteDirectories() throws Exception {
        // Deleting through the handles needs a slave manager; the test directories are only on disk here
        FileUtils.deleteDirectory(new File("userdata"));
    }

    @BeforeEach
    void setUp() {
        new TestContext();
        Properties cfg = new Properties();
        cfg.setProperty("race.section.1", "MOVIES");
        cfg.setProperty("exclude", "Excluded");
        _config = IMDBConfig.createForTesting(cfg);
    }

    @AfterEach
    void tearDown() {
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread instanceof IMDBPrintThread) {
                thread.interrupt();
            }
        }
        IMDBConfig.createForTesting(new Properties());
        TestContext.reset();
    }

    private static void stor(String cwd, String argument, int code) {
        new IMDBPostHook().imdb(new CommandRequest(argument, "STOR", new DirectoryHandle(cwd), "user"),
                new CommandResponse(code, "done"));
    }

    private void readQueuedItem() {
        IMDBQueueItem item = _config.getItemToProcess();
        assertNotNull(item);
        _config.getQueue().done(item);
    }

    @Test
    void nfoReadBeforeItsDataArrivedIsReadAgain() {
        // The file is created, and read before its data is there
        _config.queueNfo("movie.nfo", new DirectoryHandle(RELEASE));
        readQueuedItem();
        assertEquals(0, _config.getQueueSize());

        stor(RELEASE, "movie.nfo", 226);
        assertEquals(1, _config.getQueueSize());
        assertTrue(_config.getQueue().isNfoPending(RELEASE));
    }

    @Test
    void nfoStillInTheQueueIsNotQueuedTwice() {
        _config.queueNfo("movie.nfo", new DirectoryHandle(RELEASE));
        stor(RELEASE, "movie.nfo", 226);
        assertEquals(1, _config.getQueueSize());
    }

    @Test
    void upperCaseExtensionIsReadAgainToo() {
        stor("/", RELEASE + "/MOVIE.NFO", 226);
        assertTrue(_config.getQueue().isNfoPending(RELEASE));
    }

    @Test
    void otherUploadsAreNotQueued() {
        stor(RELEASE, "movie.nfo", 426);
        stor(RELEASE, "movie.rar", 226);
        stor(RELEASE, "imdb.nfo", 226);
        stor("/MOVIES/Excluded", "movie.nfo", 226);
        stor("/OTHER", "movie.nfo", 226);
        assertEquals(0, _config.getQueueSize());
    }
}
