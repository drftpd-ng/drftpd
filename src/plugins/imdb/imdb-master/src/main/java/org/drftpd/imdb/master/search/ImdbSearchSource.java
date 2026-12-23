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
package org.drftpd.imdb.master.search;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;

/**
 * A service that finds movies by title (RFC 0002, part 4). Implementations only contact their own
 * fixed host, URL-encode everything taken from a release name and never log their API key.
 */
public interface ImdbSearchSource {
    Pattern IMDB_ID = Pattern.compile("tt\\d{7,10}");

    /** @return the name used in search.source */
    String name();

    /** @return the only host this source contacts */
    String host();

    /**
     * @param title title from the release name
     * @param year  year from the release name, or null
     */
    List<Candidate> search(String title, Integer year) throws IOException;

    /**
     * @return the IMDB id (tt...) of a hit returned by {@link #search}, or null when it has none
     */
    default String resolveImdbId(Candidate candidate) throws IOException {
        return candidate.id();
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    static boolean isImdbId(String id) {
        return id != null && IMDB_ID.matcher(id).matches();
    }

    /** @return the first four digit year at the start of the text, or null */
    static Integer parseYear(String text) {
        if (text == null || text.length() < 4) {
            return null;
        }
        String y = text.substring(0, 4);
        return y.chars().allMatch(Character::isDigit) ? Integer.valueOf(y) : null;
    }
}
