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
package org.drftpd.imdb.common;

import org.drftpd.common.dynamicdata.Key;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Serializable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @author lh
 */
public class IMDBInfo implements Serializable {

    /**
     * The value Java computed for the class before 5.0. Pinned so that slaves and masters of
     * different versions can still exchange it (AsyncResponseIMDBInfo): new fields read as null.
     */
    private static final long serialVersionUID = 5320735947055369802L;

    private static final Pattern IMDB_ID = Pattern.compile("tt\\d+");

    public static final Key<IMDBInfo> IMDBINFO = new Key<>(IMDBInfo.class, "imdb");

    /** The IMDB id was read from an .nfo file in the release (the only source before 5.0). */
    public static final String SOURCE_NFO = "nfo";
    /** The IMDB id was found by searching the release name. */
    public static final String SOURCE_SEARCH = "search";

    private String _nfoFileName = null;
    private String _nfoURL = null;
    private long _checksum = 0L;

    // IMDB DATA
    private String _title = "N|A";
    private Integer _year;
    private String _language = "N|A";
    private String _country = "N|A";
    private String _director = "N|A";
    private String _genres = "N|A";
    private String _plot = "N|A";
    private Integer _rating;
    private Integer _votes;
    private Integer _runtime;
    private boolean _foundMovie = false;

    /** Where the IMDB id came from, see {@link #getSource()}. Null in objects stored before 5.0. */
    private String _source;
    /** Match score of a name search (0-100); null for an NFO, kept when an NFO confirms the search result. */
    private Integer _score;

    /**
     * Constructor for IMDBInfo
     */
    public IMDBInfo() { }

    public static IMDBInfo importNFOInfoFromFile(BufferedReader in) throws IOException {
        String line;
        String url = null;
        try {
            while ((line = in.readLine()) != null) {
                if (line.length() == 0) {
                    continue;
                }
                line = line.toLowerCase();
                if (line.contains("/title/tt")) {
                    url = "https://imdb.com/title/" + line.replaceAll(".*/title/(tt\\d+).*", "$1");
                    break;
                }
            }
        } finally {
            if (in != null) {
                in.close();
            }
        }
        IMDBInfo tmp = new IMDBInfo();
        tmp.setURL(url);
        return tmp;
    }

    public String getNFOFileName() {
        return _nfoFileName;
    }

    public void setNFOFileName(String name) {
        _nfoFileName = name;
    }

    public String getURL() {
        return _nfoURL;
    }

    public void setURL(String url) {
        _nfoURL = url;
    }

    public long getChecksum() {
        return _checksum;
    }

    public void setChecksum(long value) {
        _checksum = value;
    }

    public String getTitle() {
        return _title;
    }

    public void setTitle(String title) {
        _title = title;
    }

    public Integer getYear() {
        return _year;
    }

    public void setYear(Integer year) {
        _year = year;
    }

    public String getLanguage() {
        return _language;
    }

    public void setLanguage(String language) {
        _language = language;
    }

    public String getCountry() {
        return _country;
    }

    public void setCountry(String country) {
        _country = country;
    }

    public String getDirector() {
        return _director;
    }

    public void setDirector(String director) {
        _director = director;
    }

    public String getGenres() {
        return _genres;
    }

    public void setGenres(String genres) {
        _genres = genres;
    }

    public Integer getRating() {
        return _rating;
    }

    public void setRating(Integer rating) {
        _rating = rating;
    }

    public String getPlot() {
        return _plot;
    }

    public void setPlot(String plot) {
        _plot = plot;
    }

    public Integer getVotes() {
        return _votes;
    }

    public void setVotes(Integer votes) {
        _votes = votes;
    }

    public Integer getRuntime() {
        return _runtime;
    }

    public void setRuntime(Integer runtime) {
        _runtime = runtime;
    }

    public boolean getMovieFound() {
        return _foundMovie;
    }

    public void setMovieFound(boolean foundMovie) {
        _foundMovie = foundMovie;
    }

    /**
     * @return {@link #SOURCE_NFO} or {@link #SOURCE_SEARCH}. Metadata stored before the field existed
     * has no value and reads as {@link #SOURCE_NFO}, which is where it came from.
     */
    public String getSource() {
        return SOURCE_SEARCH.equals(_source) ? SOURCE_SEARCH : SOURCE_NFO;
    }

    public void setSource(String source) {
        _source = source;
    }

    public boolean isFromSearch() {
        return SOURCE_SEARCH.equals(getSource());
    }

    public Integer getScore() {
        return _score;
    }

    public void setScore(Integer score) {
        _score = score;
    }

    /** @return the tt id in {@link #getURL()}, or null */
    public String getImdbId() {
        if (_nfoURL == null) {
            return null;
        }
        Matcher m = IMDB_ID.matcher(_nfoURL);
        return m.find() ? m.group() : null;
    }
}
