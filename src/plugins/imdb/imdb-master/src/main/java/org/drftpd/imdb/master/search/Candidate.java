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

/**
 * One search hit returned by an {@link ImdbSearchSource}.
 *
 * @param id    the IMDB id (tt...) or a source specific id that
 *              {@link ImdbSearchSource#resolveImdbId(Candidate)} turns into one
 * @param title the title as the source spells it
 * @param year  the year, or null when the source gives none
 * @param type  {@link #MOVIE}, {@link #TV_MOVIE} or {@link #OTHER}
 */
public record Candidate(String id, String title, Integer year, String type) {
    public static final String MOVIE = "movie";
    public static final String TV_MOVIE = "tvmovie";
    public static final String OTHER = "other";
}
