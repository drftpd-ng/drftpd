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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * TMDb API (https://www.themoviedb.org), a documented API that needs a key (non-commercial use,
 * attribution required). {@code /3/search/movie} finds TMDb ids; the IMDB id of the chosen hit comes
 * from {@code /3/movie/<id>/external_ids}. Accepts a v3 API key (sent as api_key) or a v4 read access
 * token (sent as a Bearer header).
 */
public final class TmdbSource implements ImdbSearchSource {
    public static final String NAME = "tmdb";
    public static final String HOST = "api.themoviedb.org";
    static final String ID_PREFIX = "tmdb:";

    private final String _apiKey;
    private final boolean _bearer;
    private final HttpFetcher _fetcher;

    public TmdbSource(String apiKey, HttpFetcher fetcher) {
        _apiKey = apiKey;
        // v4 read access tokens are JWTs
        _bearer = apiKey.startsWith("eyJ");
        _fetcher = fetcher;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String host() {
        return HOST;
    }

    private String keyParam() {
        return _bearer ? "" : "&api_key=" + ImdbSearchSource.encode(_apiKey);
    }

    private Map<String, String> headers() {
        return _bearer ? Map.of("Authorization", "Bearer " + _apiKey) : Map.of();
    }

    URI searchUri(String title, Integer year) {
        StringBuilder sb = new StringBuilder("https://").append(HOST)
                .append("/3/search/movie?include_adult=false&language=en-US&query=")
                .append(ImdbSearchSource.encode(title));
        if (year != null) {
            sb.append("&year=").append(year);
        }
        sb.append(keyParam());
        return URI.create(sb.toString());
    }

    URI externalIdsUri(long tmdbId) {
        String uri = "https://" + HOST + "/3/movie/" + tmdbId + "/external_ids";
        return URI.create(_bearer ? uri : uri + "?" + keyParam().substring(1));
    }

    @Override
    public List<Candidate> search(String title, Integer year) throws IOException {
        JsonObject root = JsonUtil.parseObject(_fetcher.get(searchUri(title, year), headers()), HOST);
        List<Candidate> result = new ArrayList<>();
        JsonElement results = root.get("results");
        if (results == null || !results.isJsonArray()) {
            return result;
        }
        for (JsonElement e : results.getAsJsonArray()) {
            if (!e.isJsonObject()) {
                continue;
            }
            JsonObject o = e.getAsJsonObject();
            Integer id = JsonUtil.integer(o, "id");
            if (id == null || id <= 0) {
                continue;
            }
            Integer y = ImdbSearchSource.parseYear(JsonUtil.string(o, "release_date"));
            String t = JsonUtil.string(o, "title");
            String original = JsonUtil.string(o, "original_title");
            if (t != null) {
                result.add(new Candidate(ID_PREFIX + id, t, y, Candidate.MOVIE));
            }
            if (original != null && !original.equals(t)) {
                result.add(new Candidate(ID_PREFIX + id, original, y, Candidate.MOVIE));
            }
        }
        return result;
    }

    @Override
    public String resolveImdbId(Candidate candidate) throws IOException {
        if (candidate.id() == null || !candidate.id().startsWith(ID_PREFIX)) {
            return null;
        }
        long tmdbId;
        try {
            tmdbId = Long.parseLong(candidate.id().substring(ID_PREFIX.length()));
        } catch (NumberFormatException e) {
            return null;
        }
        JsonObject root = JsonUtil.parseObject(_fetcher.get(externalIdsUri(tmdbId), headers()), HOST);
        String imdbId = JsonUtil.string(root, "imdb_id");
        return ImdbSearchSource.isImdbId(imdbId) ? imdbId : null;
    }
}
