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
package org.drftpd.zipscript.master.files;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

public class PlaylistTest {

    @Test
    void namedAfterTheSfv() {
        assertEquals("00-artist-album.m3u", Playlist.fileName("00-artist-album.sfv", List.of("01-a.mp3", "x.nfo")));
        assertEquals("00-a.b.m3u", Playlist.fileName("00-a.b.SFV", List.of()));
    }

    @Test
    void existingPlaylistIsKept() {
        assertNull(Playlist.fileName("a.sfv", List.of("01-a.mp3", "Other.M3U")));
        assertNull(Playlist.fileName("a.sfv", List.of("other.m3u8")));
    }

    @Test
    void sortedAudioFilesOnly() {
        assertEquals("01-a.mp3\r\n02-B.FLAC\r\n03-c.MP3\r\n",
                Playlist.content(List.of("03-c.MP3", "cover.jpg", "01-a.mp3", "02-B.FLAC")));
    }

    @Test
    void noAudioNoPlaylist() {
        assertNull(Playlist.content(List.of("a.rar", "a.r00")));
    }
}
