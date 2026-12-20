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
package org.drftpd.imdb.master.hooks;

import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.dataconnection.DataConnectionHandler;
import org.drftpd.master.sections.def.SectionManager;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The IMDB post hook must act on the directory the uploaded file went to, not on the
 * client's current directory, and must never fail for the root directory.
 */
class IMDBPostHookTest {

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

    @BeforeEach
    void setUp() {
        new TestContext();
    }

    @AfterEach
    void tearDown() {
        TestContext.reset();
    }

    private static CommandRequest stor(String cwd, String argument) {
        return new CommandRequest(argument, "STOR", new DirectoryHandle(cwd), "user");
    }

    private static CommandResponse ok() {
        return new CommandResponse(226, "Transfer complete");
    }

    @Test
    void nfoUploadedToRootFromRootDoesNothing() {
        assertDoesNotThrow(() -> new IMDBPostHook().imdb(stor("/", "movie.nfo"), ok()));
    }

    @Test
    void nfoUploadedByAbsolutePathToRootFromSectionDoesNothing() {
        assertDoesNotThrow(() -> new IMDBPostHook().imdb(stor("/MOVIES/Rel-GRP", "/movie.nfo"), ok()));
    }

    @Test
    void nonNfoUploadIsIgnoredFromRoot() {
        assertDoesNotThrow(() -> new IMDBPostHook().imdb(stor("/", "/MOVIES/Rel-GRP/file.rar"), ok()));
    }

    @Test
    void uploadDirectoryRelativeArgumentUsesCurrentDirectory() {
        assertEquals("/MOVIES/Rel-GRP",
                IMDBPostHook.uploadDirectory(stor("/MOVIES/Rel-GRP", "movie.nfo"), ok()).getPath());
    }

    @Test
    void uploadDirectoryAbsoluteArgumentIgnoresCurrentDirectory() {
        assertEquals("/MOVIES/Rel-GRP",
                IMDBPostHook.uploadDirectory(stor("/", "/MOVIES/Rel-GRP/movie.nfo"), ok()).getPath());
    }

    @Test
    void uploadDirectoryRelativeSubdirectoryArgument() {
        assertEquals("/MOVIES/Rel-GRP/CD1",
                IMDBPostHook.uploadDirectory(stor("/MOVIES/Rel-GRP", "CD1/movie.nfo"), ok()).getPath());
    }

    @Test
    void uploadDirectoryPrefersTransferredFile() {
        CommandResponse response = ok();
        response.setObject(DataConnectionHandler.TRANSFER_FILE, new FileHandle("/MOVIES/Rel-GRP/movie.nfo"));
        assertEquals("/MOVIES/Rel-GRP", IMDBPostHook.uploadDirectory(stor("/", "movie.nfo"), response).getPath());
    }
}
