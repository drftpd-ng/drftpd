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
 * OMDb API (https://www.omdbapi.com), a documented API that needs a key. The search answer
 * already carries the IMDB id: {@code ?s=<title>&y=<year>&type=movie}.
 */
public final class OmdbSource implements ImdbSearchSource {
    public static final String NAME = "omdb";
    public static final String HOST = "www.omdbapi.com";

    private final String _apiKey;
    private final HttpFetcher _fetcher;

    public OmdbSource(String apiKey, HttpFetcher fetcher) {
        _apiKey = apiKey;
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

    URI searchUri(String title, Integer year) {
        StringBuilder sb = new StringBuilder("https://").append(HOST).append("/?apikey=")
                .append(ImdbSearchSource.encode(_apiKey))
                .append("&type=movie&s=").append(ImdbSearchSource.encode(title));
        if (year != null) {
            sb.append("&y=").append(year);
        }
        return URI.create(sb.toString());
    }

    @Override
    public List<Candidate> search(String title, Integer year) throws IOException {
        JsonObject root = JsonUtil.parseObject(_fetcher.get(searchUri(title, year), Map.of()), HOST);
        List<Candidate> result = new ArrayList<>();
        if ("False".equalsIgnoreCase(JsonUtil.string(root, "Response"))) {
            String error = JsonUtil.string(root, "Error");
            if (error == null || error.contains("not found") || error.contains("Too many results")) {
                return result;
            }
            // e.g. "Invalid API key!" or "Request limit reached!": report it, without the key
            throw new IOException(HOST + ": " + (error.length() > 100 ? error.substring(0, 100) : error));
        }
        JsonElement search = root.get("Search");
        if (search == null || !search.isJsonArray()) {
            return result;
        }
        for (JsonElement e : search.getAsJsonArray()) {
            if (!e.isJsonObject()) {
                continue;
            }
            JsonObject o = e.getAsJsonObject();
            String id = JsonUtil.string(o, "imdbID");
            if (!ImdbSearchSource.isImdbId(id)) {
                continue;
            }
            String type = "movie".equalsIgnoreCase(JsonUtil.string(o, "Type")) ? Candidate.MOVIE : Candidate.OTHER;
            result.add(new Candidate(id, JsonUtil.string(o, "Title"),
                    ImdbSearchSource.parseYear(JsonUtil.string(o, "Year")), type));
        }
        return result;
    }
}
