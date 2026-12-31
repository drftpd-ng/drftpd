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
package org.drftpd.zipscript.master.flac.vfs;

import org.drftpd.common.dynamicdata.Key;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.zipscript.common.flac.FlacInfo;
import org.drftpd.zipscript.common.flac.VorbisTag;
import org.junit.jupiter.api.Test;

import java.io.FileNotFoundException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class ZipscriptVFSDataFlacTest {

    /** Counts what is stored: an event is published each time. */
    private static class Dir extends DirectoryHandle {
        private FlacInfo _info;
        private int _stored;

        Dir() {
            super("/FLAC/Rel-GRP");
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T getPluginMetaData(Key<T> key) throws KeyNotFoundException {
            if (_info == null) {
                throw new KeyNotFoundException();
            }
            return (T) _info;
        }

        @Override
        public <T> void addPluginMetaData(Key<T> key, T object) {
            _info = (FlacInfo) object;
            _stored++;
        }
    }

    /** What the slave sends: always with a tag, its texts are empty if the file has none. */
    private static FlacInfo info(String artist, String genre, String year) {
        FlacInfo info = new FlacInfo();
        VorbisTag tag = new VorbisTag();
        tag.setArtist(artist);
        tag.setGenre(genre);
        tag.setYear(year);
        info.setVorbisTag(tag);
        return info;
    }

    @Test
    void releaseWithoutUsableTagsIsAnnouncedOnce() throws FileNotFoundException {
        for (String[] tag : new String[][]{{"", "", ""}, {"Artist", "", "1995"}, {"Artist", "Jazz", ""}}) {
            Dir dir = new Dir();
            for (int listing = 0; listing < 5; listing++) {
                FlacInfo read = info(tag[0], tag[1], tag[2]); // a new one from the slave each time
                assertSame(read, ZipscriptVFSDataFlac.updateDirInfo(dir, read));
            }
            assertEquals(1, dir._stored);
        }
    }

    @Test
    void aTagFoundLaterIsAnnounced() throws FileNotFoundException {
        Dir dir = new Dir();
        ZipscriptVFSDataFlac.updateDirInfo(dir, info("Artist", "", ""));
        FlacInfo tagged = info("Artist", "Jazz", "1995");
        assertSame(tagged, ZipscriptVFSDataFlac.updateDirInfo(dir, tagged));
        assertEquals(2, dir._stored);
        assertSame(tagged, ZipscriptVFSDataFlac.updateDirInfo(dir, info("Other", "Rock", "2001")), "the first usable one stays");
        assertSame(tagged, ZipscriptVFSDataFlac.updateDirInfo(dir, null));
        assertEquals(2, dir._stored);
    }

    @Test
    void anIncompleteTagReplacesAnEmptyOne() throws FileNotFoundException {
        Dir dir = new Dir();
        ZipscriptVFSDataFlac.updateDirInfo(dir, info("", "", ""));
        FlacInfo artistOnly = info("Artist", "", "");
        ZipscriptVFSDataFlac.updateDirInfo(dir, artistOnly);
        assertSame(artistOnly, dir._info);
        ZipscriptVFSDataFlac.updateDirInfo(dir, info("Artist", "", ""));
        ZipscriptVFSDataFlac.updateDirInfo(dir, info("", "", ""));
        assertSame(artistOnly, dir._info);
        assertEquals(2, dir._stored);
    }

    @Test
    void anIncompleteTagReplacesOneThatSaysLess() throws FileNotFoundException {
        Dir dir = new Dir();
        FlacInfo titleOnly = info("", "", "");
        titleOnly.getVorbisTag().setTitle("Title");
        titleOnly.getVorbisTag().setAlbum("Album");
        ZipscriptVFSDataFlac.updateDirInfo(dir, titleOnly);
        FlacInfo noYear = info("Artist", "Jazz", "");
        ZipscriptVFSDataFlac.updateDirInfo(dir, noYear);
        assertSame(noYear, dir._info);
        for (int listing = 0; listing < 5; listing++) {
            ZipscriptVFSDataFlac.updateDirInfo(dir, titleOnly);
            ZipscriptVFSDataFlac.updateDirInfo(dir, info("Artist", "Jazz", ""));
        }
        assertSame(noYear, dir._info);
        assertEquals(2, dir._stored);
    }

    @Test
    void nothingReadIsNotAnnounced() throws FileNotFoundException {
        Dir dir = new Dir();
        assertNull(ZipscriptVFSDataFlac.updateDirInfo(dir, null));
        assertEquals(0, dir._stored);
    }
}
