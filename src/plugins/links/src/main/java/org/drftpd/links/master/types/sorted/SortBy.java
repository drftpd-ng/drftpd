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
package org.drftpd.links.master.types.sorted;

import java.util.Locale;

/**
 * The metadata a {@code SORTED} links.conf entry sorts releases by ({@code x.sortby}).
 */
public enum SortBy {
    /** ID3 (MP3) or Vorbis comment (FLAC) genre of the release. */
    GENRE,
    /** ID3 (MP3) or Vorbis comment (FLAC) year of the release, first 4-digit year only. */
    YEAR,
    /** ID3 (MP3) or Vorbis comment (FLAC) artist of the release. */
    ARTIST,
    /** Audio stream language(s) reported by the mediainfo plugin. */
    LANGUAGE;

    /**
     * @return the value for a {@code x.sortby} setting (case-insensitive, trimmed), null if it is
     * missing or not one of genre, year, artist, language
     */
    public static SortBy parse(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim().toUpperCase(Locale.ROOT);
        for (SortBy s : values()) {
            if (s.name().equals(v)) {
                return s;
            }
        }
        return null;
    }

    /** True for the values read from the zipscript's ID3/FLAC tags. */
    public boolean isTag() {
        return this != LANGUAGE;
    }
}
