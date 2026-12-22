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
import java.util.Locale;
import java.util.Map;

/**
 * The IMDb suggestion endpoint used by the imdb.com search box
 * ({@code https://v3.sg.media-imdb.com/suggestion/x/<query>.json}). No key, returns IMDB ids directly,
 * but it is undocumented, can change or be blocked without notice, and IMDb's conditions of use forbid
 * automated data collection without permission. Only used when search.source=suggest is set explicitly.
 */
public final class SuggestSource implements ImdbSearchSource {
    public static final String NAME = "suggest";
    public static final String HOST = "v3.sg.media-imdb.com";

    private final HttpFetcher _fetcher;

    public SuggestSource(HttpFetcher fetcher) {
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
        String query = (year == null ? title : title + " " + year).toLowerCase(Locale.ROOT);
        // A path segment: spaces must be %20, not '+'
        String encoded = ImdbSearchSource.encode(query).replace("+", "%20");
        return URI.create("https://" + HOST + "/suggestion/x/" + encoded + ".json");
    }

    @Override
    public List<Candidate> search(String title, Integer year) throws IOException {
        JsonObject root = JsonUtil.parseObject(_fetcher.get(searchUri(title, year), Map.of()), HOST);
        List<Candidate> result = new ArrayList<>();
        JsonElement d = root.get("d");
        if (d == null || !d.isJsonArray()) {
            return result;
        }
        for (JsonElement e : d.getAsJsonArray()) {
            if (!e.isJsonObject()) {
                continue;
            }
            JsonObject o = e.getAsJsonObject();
            String id = JsonUtil.string(o, "id");
            if (!ImdbSearchSource.isImdbId(id)) {
                // names (nm...) and lists
                continue;
            }
            String qid = JsonUtil.string(o, "qid");
            String type;
            if ("movie".equals(qid)) {
                type = Candidate.MOVIE;
            } else if ("tvMovie".equals(qid)) {
                type = Candidate.TV_MOVIE;
            } else {
                type = Candidate.OTHER;
            }
            result.add(new Candidate(id, JsonUtil.string(o, "l"), JsonUtil.integer(o, "y"), type));
        }
        return result;
    }
}
