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
package org.drftpd.zipscript.master.mp3.vfs;

import org.drftpd.common.dynamicdata.Key;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.zipscript.common.mp3.ID3Tag;
import org.drftpd.zipscript.common.mp3.MP3Info;
import org.junit.jupiter.api.Test;

import java.io.FileNotFoundException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class ZipscriptVFSDataMP3Test {

    /** Counts what is stored: an event is published each time. */
    private static class Dir extends DirectoryHandle {
        private MP3Info _info;
        private int _stored;

        Dir() {
            super("/MP3/Rel-GRP");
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
            _info = (MP3Info) object;
            _stored++;
        }
    }

    private static MP3Info tagged() {
        MP3Info info = new MP3Info();
        ID3Tag tag = new ID3Tag();
        tag.setYear("1995");
        tag.setGenre((byte) 8);
        info.setID3Tag(tag);
        return info;
    }

    @Test
    void releaseWithoutTagsIsAnnouncedOnce() throws FileNotFoundException {
        Dir dir = new Dir();
        for (int listing = 0; listing < 5; listing++) {
            MP3Info read = new MP3Info(); // a new one from the slave each time
            assertSame(read, ZipscriptVFSDataMP3.updateDirInfo(dir, read));
        }
        assertEquals(1, dir._stored);
    }

    @Test
    void aTagFoundLaterIsAnnounced() throws FileNotFoundException {
        Dir dir = new Dir();
        ZipscriptVFSDataMP3.updateDirInfo(dir, new MP3Info());
        MP3Info tagged = tagged();
        assertSame(tagged, ZipscriptVFSDataMP3.updateDirInfo(dir, tagged));
        assertEquals(2, dir._stored);
        assertSame(tagged, ZipscriptVFSDataMP3.updateDirInfo(dir, tagged()), "the first usable one stays");
        assertSame(tagged, ZipscriptVFSDataMP3.updateDirInfo(dir, null));
        assertEquals(2, dir._stored);
    }

    @Test
    void anIncompleteTagReplacesNoTag() throws FileNotFoundException {
        Dir dir = new Dir();
        ZipscriptVFSDataMP3.updateDirInfo(dir, new MP3Info());
        MP3Info artistOnly = new MP3Info();
        ID3Tag tag = new ID3Tag();
        tag.setArtist("Artist");
        tag.setYear("");
        artistOnly.setID3Tag(tag);
        ZipscriptVFSDataMP3.updateDirInfo(dir, artistOnly);
        assertSame(artistOnly, dir._info);
        ZipscriptVFSDataMP3.updateDirInfo(dir, artistOnly);
        ZipscriptVFSDataMP3.updateDirInfo(dir, new MP3Info());
        assertSame(artistOnly, dir._info);
        assertEquals(2, dir._stored);
    }

    @Test
    void anIncompleteTagReplacesOneThatSaysLess() throws FileNotFoundException {
        Dir dir = new Dir();
        MP3Info titleOnly = new MP3Info();
        ID3Tag tag = new ID3Tag();
        tag.setTitle("Title");
        titleOnly.setID3Tag(tag);
        ZipscriptVFSDataMP3.updateDirInfo(dir, titleOnly);
        MP3Info noYear = tagged();
        noYear.getID3Tag().setYear("");
        for (int listing = 0; listing < 5; listing++) {
            ZipscriptVFSDataMP3.updateDirInfo(dir, noYear);
            ZipscriptVFSDataMP3.updateDirInfo(dir, titleOnly);
        }
        assertSame(noYear, dir._info);
        assertEquals(2, dir._stored);
    }

    @Test
    void nothingReadIsNotAnnounced() throws FileNotFoundException {
        Dir dir = new Dir();
        assertNull(ZipscriptVFSDataMP3.updateDirInfo(dir, null));
        assertEquals(0, dir._stored);
    }

    @Test
    void untaggedTrackIsJudgedByTheAlbumInfoWhenThereIsOne() {
        MP3Info album = new MP3Info();
        MP3Info untagged = new MP3Info();
        assertSame(album.getID3Tag(), ZipscriptVFSDataMP3.pickForRules(album, untagged).getID3Tag());
    }

    @Test
    void albumTagButOwnBitrate() {
        MP3Info album = new MP3Info();
        ID3Tag tag = new ID3Tag();
        tag.setYear("1995");
        album.setID3Tag(tag);
        album.setBitrate(320000);
        album.setEncodingtype("CBR");
        MP3Info bonus = new MP3Info();
        bonus.setBitrate(128000);
        bonus.setEncodingtype("VBR");

        MP3Info picked = ZipscriptVFSDataMP3.pickForRules(album, bonus);
        assertSame(tag, picked.getID3Tag());
        assertEquals(128000, picked.getBitrate());
        assertEquals("VBR", picked.getEncodingtype());
        // unreadable file: the album's bitrate is kept, so allowed.bitrates still applies
        assertEquals(320000, ZipscriptVFSDataMP3.pickForRules(album, null).getBitrate());
        assertEquals("CBR", ZipscriptVFSDataMP3.pickForRules(album, null).getEncodingtype());
        assertSame(tag, ZipscriptVFSDataMP3.pickForRules(album, null).getID3Tag());
    }

    @Test
    void untaggedTrackUsesItsOwnInfoWithoutAlbumInfo() {
        MP3Info untagged = new MP3Info();
        assertSame(untagged, ZipscriptVFSDataMP3.pickForRules(null, untagged));
        assertNull(ZipscriptVFSDataMP3.pickForRules(null, null));
    }
}
