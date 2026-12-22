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

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * The .m3u playlist of an audio release (m3u.create.enabled in zipscript.conf).
 */
final class Playlist {

    private Playlist() {
    }

    /**
     * @param sfvName  name of the .sfv of the release
     * @param dirFiles names of all files in the directory
     * @return the name of the playlist (the one of the .sfv, with .m3u), or null if the directory already has one
     */
    static String fileName(String sfvName, Collection<String> dirFiles) {
        for (String name : dirFiles) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".m3u") || lower.endsWith(".m3u8")) {
                return null;
            }
        }
        int dot = sfvName.lastIndexOf('.');
        return (dot > 0 ? sfvName.substring(0, dot) : sfvName) + ".m3u";
    }

    /**
     * @param releaseFiles names of the files of the release
     * @return the MP3 and FLAC files, one per line sorted by name, or null if there are none
     */
    static String content(Collection<String> releaseFiles) {
        List<String> tracks = new ArrayList<>();
        for (String name : releaseFiles) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".mp3") || lower.endsWith(".flac")) {
                tracks.add(name);
            }
        }
        if (tracks.isEmpty()) {
            return null;
        }
        tracks.sort(String.CASE_INSENSITIVE_ORDER);
        return String.join("\r\n", tracks) + "\r\n";
    }
}
