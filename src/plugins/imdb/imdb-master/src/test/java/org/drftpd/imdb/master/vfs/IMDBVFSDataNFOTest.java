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
package org.drftpd.imdb.master.vfs;

import org.apache.commons.io.FileUtils;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.imdb.common.IMDBInfo;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.VirtualFileSystem;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Characterises {@link IMDBVFSDataNFO#getIMDBInfo()} on a real VFS; reading the NFO through a slave
 * is replaced by a stub.
 */
class IMDBVFSDataNFOTest {
    private static final DirectoryHandle ROOT = new DirectoryHandle("/");

    @BeforeAll
    static void setUp() {
        VirtualFileSystem.getVirtualFileSystem();
    }

    @AfterAll
    static void tearDown() throws Exception {
        // Deleting through the handles needs a slave manager; the test directories are only on disk here
        FileUtils.deleteDirectory(new File("userdata"));
    }

    /** The slave answer: an IMDBInfo, or an exception */
    private static final class Stub extends IMDBVFSDataNFO {
        private final Object _answer;
        final AtomicInteger reads = new AtomicInteger();

        Stub(DirectoryHandle dir, Object answer) {
            super(dir);
            _answer = answer;
        }

        @Override
        protected IMDBInfo readNFOInfo() throws IOException, SlaveUnavailableException {
            reads.incrementAndGet();
            if (_answer instanceof IOException e) {
                throw e;
            }
            if (_answer instanceof SlaveUnavailableException e) {
                throw e;
            }
            return (IMDBInfo) _answer;
        }
    }

    private static DirectoryHandle dir(String name) throws Exception {
        return ROOT.createDirectoryUnchecked(name, "drftpd", "drftpd");
    }

    private static FileHandle nfoFile(DirectoryHandle dir, long checksum) throws Exception {
        FileHandle f = dir.createFileUnchecked("release.nfo", "drftpd", "drftpd", new RemoteSlave("slave1"));
        f.setCheckSum(checksum);
        return f;
    }

    private static IMDBInfo nfoInfo(String id, long checksum) {
        IMDBInfo info = new IMDBInfo();
        info.setURL("https://imdb.com/title/" + id);
        info.setNFOFileName("release.nfo");
        info.setChecksum(checksum);
        return info;
    }

    private static IMDBInfo searchInfo(String id) {
        IMDBInfo info = new IMDBInfo();
        info.setURL("https://imdb.com/title/" + id);
        info.setSource(IMDBInfo.SOURCE_SEARCH);
        info.setScore(100);
        info.setTitle("Searched");
        info.setMovieFound(true);
        return info;
    }

    @Test
    void storedNfoDataWithSameChecksumIsReused() throws Exception {
        DirectoryHandle dir = dir("Nfo.Same.2020.1080p.BluRay.x264-GRP");
        nfoFile(dir, 42L);
        IMDBInfo stored = nfoInfo("tt0000001", 42L);
        dir.addPluginMetaData(IMDBInfo.IMDBINFO, stored);
        Stub stub = new Stub(dir, nfoInfo("tt0000009", 42L));
        assertEquals("tt0000001", stub.getIMDBInfo().getImdbId());
        assertEquals(0, stub.reads.get());
    }

    @Test
    void storedNfoDataWithOtherChecksumIsReadAgain() throws Exception {
        DirectoryHandle dir = dir("Nfo.Changed.2020.1080p.BluRay.x264-GRP");
        nfoFile(dir, 43L);
        dir.addPluginMetaData(IMDBInfo.IMDBINFO, nfoInfo("tt0000001", 42L));
        Stub stub = new Stub(dir, nfoInfo("tt0000002", 43L));
        assertEquals("tt0000002", stub.getIMDBInfo().getImdbId());
        assertEquals(1, stub.reads.get());
        // The stale data was removed
        assertThrows(KeyNotFoundException.class, () -> dir.getPluginMetaData(IMDBInfo.IMDBINFO));
    }

    @Test
    void noStoredDataReadsTheNfo() throws Exception {
        DirectoryHandle dir = dir("Nfo.New.2020.1080p.BluRay.x264-GRP");
        Stub stub = new Stub(dir, new FileNotFoundException("No NFO file with IMDB link in directory"));
        assertThrows(FileNotFoundException.class, stub::getIMDBInfo);
    }

    @Test
    void searchDataIsKeptWithoutAnNfoLink() throws Exception {
        DirectoryHandle dir = dir("Search.Kept.2020.1080p.BluRay.x264-GRP");
        dir.addPluginMetaData(IMDBInfo.IMDBINFO, searchInfo("tt0000001"));
        // No NFO, or an NFO without a link (the slave path ends in SlaveUnavailableException)
        for (Object answer : new Object[]{new FileNotFoundException("none"), new SlaveUnavailableException("no link")}) {
            IMDBInfo info = new Stub(dir, answer).getIMDBInfo();
            assertTrue(info.isFromSearch());
            assertEquals("tt0000001", info.getImdbId());
        }
    }

    @Test
    void nfoLinkReplacesSearchData() throws Exception {
        DirectoryHandle dir = dir("Search.Replaced.2020.1080p.BluRay.x264-GRP");
        dir.addPluginMetaData(IMDBInfo.IMDBINFO, searchInfo("tt0000001"));
        IMDBInfo fromNfo = nfoInfo("tt0000002", 7L);
        IMDBInfo info = new Stub(dir, fromNfo).getIMDBInfo();
        assertSame(fromNfo, info);
        assertFalse(info.isFromSearch());
        assertFalse(info.getMovieFound());
    }

    @Test
    void cacheReturnsStoredDataOrNull() throws Exception {
        DirectoryHandle dir = dir("Cache.2020.1080p.BluRay.x264-GRP");
        assertEquals(null, new IMDBVFSDataNFO(dir).getIMDBInfoFromCache());
        dir.addPluginMetaData(IMDBInfo.IMDBINFO, searchInfo("tt0000001"));
        assertTrue(new IMDBVFSDataNFO(dir).getIMDBInfoFromCache().isFromSearch());
    }
}
