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
package org.drftpd.imdb.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.imdb.common.IMDBInfo;

/**
 * An IMDB link in an NFO is authoritative and replaces data found by name search (RFC 0002, part 3).
 */
public final class IMDBSourcePrecedence {
    private static final Logger logger = LogManager.getLogger(IMDBSourcePrecedence.class);

    private IMDBSourcePrecedence() {
    }

    /**
     * @param stored  the data stored on the directory, found by name search
     * @param fromNfo the data read from the NFO (URL, NFO name and checksum; no details yet)
     * @param path    the directory, for the log
     * @return the data to store: the NFO's, with the details of the search result kept when both name
     * the same title (no new fetch), or without details when they differ (the caller fetches them)
     */
    public static IMDBInfo nfoOverSearch(IMDBInfo stored, IMDBInfo fromNfo, String path) {
        fromNfo.setSource(IMDBInfo.SOURCE_NFO);
        String searchId = stored.getImdbId();
        String nfoId = fromNfo.getImdbId();
        if (nfoId != null && nfoId.equals(searchId) && stored.getMovieFound()) {
            fromNfo.setTitle(stored.getTitle());
            fromNfo.setYear(stored.getYear());
            fromNfo.setLanguage(stored.getLanguage());
            fromNfo.setCountry(stored.getCountry());
            fromNfo.setDirector(stored.getDirector());
            fromNfo.setGenres(stored.getGenres());
            fromNfo.setPlot(stored.getPlot());
            fromNfo.setRating(stored.getRating());
            fromNfo.setVotes(stored.getVotes());
            fromNfo.setRuntime(stored.getRuntime());
            fromNfo.setMovieFound(true);
            // Keep the score: it tells the NFO announce that this movie was announced already
            fromNfo.setScore(stored.getScore());
            logger.debug("NFO in {} confirms the IMDB id found by name search ({})", path, nfoId);
        } else {
            fromNfo.setScore(null);
            fromNfo.setMovieFound(false);
            logger.info("IMDB id {} from the NFO in {} replaces {} found by name search", nfoId, path, searchId);
        }
        return fromNfo;
    }
}
