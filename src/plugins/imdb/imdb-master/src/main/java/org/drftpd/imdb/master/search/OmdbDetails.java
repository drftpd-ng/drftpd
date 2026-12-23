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

import com.google.gson.JsonObject;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.net.URI;
import java.text.Normalizer;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Movie details by IMDB id from the OMDb API ({@code ?i=tt...&plot=short}), used instead of scraping
 * imdb.com/title/tt.../reference, which IMDb answers with a bot challenge (HTTP 202, empty body).
 * Values are returned in the formats the IMDB plugin has always stored (see {@link Details}).
 * Answers are cached by id, so the NFO hooks of the 720p, 1080p and 2160p releases of one movie cost
 * one request (the OMDb free tier allows 1000 a day). The API key is never logged.
 */
public final class OmdbDetails {
    private static final Logger logger = LogManager.getLogger(OmdbDetails.class);

    /** Plugin-level key, used for details whatever search.enabled says */
    public static final String KEY = "omdb.apikey";
    /** The plugin's "not available" value for text fields */
    static final String NA = "N|A";

    /**
     * Details in the plugin's formats: lists (language, country, genres, director) separated by "|",
     * "N|A" for a missing text, null for a missing number, rating in tenths (8.8 = 88).
     */
    public record Details(String title, Integer year, String language, String country, String director,
                          String genres, String plot, Integer rating, Integer votes, Integer runtime) {
    }

    /** @param rateLimited the request limit was reached: nothing was fetched and nothing is cached */
    public record Result(Details details, boolean rateLimited) {
    }

    private final String _apiKey;
    private final HttpFetcher _fetcher;
    private final LongSupplier _clock;
    private final long _hitMillis;
    private final long _missMillis;
    private final SearchCache _cache;
    private final Set<String> _warned = new HashSet<>();
    private final java.util.concurrent.atomic.AtomicBoolean _limitWarned = new java.util.concurrent.atomic.AtomicBoolean();
    private final SearchRateLimiter _limiter;

    public OmdbDetails(String apiKey, HttpFetcher fetcher, long hitMillis, long missMillis, LongSupplier clock) {
        this(apiKey, fetcher, hitMillis, missMillis, clock, new SearchRateLimiter(30, clock));
    }

    /** @param limiter the request budget, shared with anything else that calls OMDb */
    public OmdbDetails(String apiKey, HttpFetcher fetcher, long hitMillis, long missMillis, LongSupplier clock,
                       SearchRateLimiter limiter) {
        _apiKey = apiKey;
        _fetcher = fetcher;
        _hitMillis = hitMillis;
        _missMillis = missMillis;
        _clock = clock;
        _cache = new SearchCache(hitMillis, missMillis, clock);
        _limiter = limiter;
    }

    /**
     * Builds the details source from imdb.conf, or returns null when no usable OMDb key is set.
     * The key is {@value #KEY}; when it is unset (or invalid) {@value SearchConfig#OMDB_KEY} is used.
     * search.cache.days, search.cache.failed_minutes, search.timeout and search.max_per_minute (one
     * budget for all OMDb requests: details, the title search and, with search.source=omdb, the name
     * search) apply, also when search.enabled is false; an invalid value is reported and its
     * default (7 days, 60 minutes, 10 seconds, 30) is used.
     *
     * @param warn receives one message per problem; never contains the key
     */
    public static OmdbDetails fromConfig(Properties cfg, Consumer<String> warn) {
        String key = resolveKey(cfg, warn);
        if (key == null) {
            return null;
        }
        int cacheDays = orDefault(SearchConfig.integer(cfg, SearchConfig.CACHE_DAYS, 7, 0, 365, warn), 7);
        int failed = orDefault(SearchConfig.integer(cfg, SearchConfig.CACHE_FAILED_MINUTES, 60, 0, 10080, warn), 60);
        int timeout = orDefault(SearchConfig.integer(cfg, SearchConfig.TIMEOUT, 10, 1, 60, warn), 10);
        int perMinute = orDefault(SearchConfig.integer(cfg, SearchConfig.MAX_PER_MINUTE, 30, 1, 1000, warn), 30);
        return new OmdbDetails(key,
                new JdkHttpFetcher(Duration.ofSeconds(timeout), Set.of(OmdbSource.HOST)),
                TimeUnit.DAYS.toMillis(cacheDays), TimeUnit.MINUTES.toMillis(failed), System::currentTimeMillis,
                new SearchRateLimiter(perMinute, System::currentTimeMillis));
    }

    /**
     * @return {@value #KEY} if set and valid, else {@value SearchConfig#OMDB_KEY} if set and valid, else null.
     * An invalid key is reported (by name) and treated as unset.
     */
    static String resolveKey(Properties cfg, Consumer<String> warn) {
        String key = SearchConfig.key(cfg, KEY, warn);
        if (key != null && !SearchConfig.isInvalid(key)) {
            return key;
        }
        key = SearchConfig.key(cfg, SearchConfig.OMDB_KEY, warn);
        return key != null && !SearchConfig.isInvalid(key) ? key : null;
    }

    private static int orDefault(Integer value, int def) {
        return value == null ? def : value;
    }

    /**
     * A free-text title search (SITE IMDB, !imdb) through OMDb with the same key, fetcher and cache
     * lifetimes, for when the name search (search.enabled) is off. Default scoring (min score 90).
     */
    public ImdbNameSearch createTitleSearch(List<String> filters, int maxYear) {
        return new ImdbNameSearch(new ReleaseNameParser(List.of(), filters, maxYear),
                new MatchScorer(90, false, false), new OmdbSource(_apiKey, _fetcher),
                new SearchCache(_hitMillis, _missMillis, _clock), _limiter);
    }

    URI detailsUri(String imdbId) {
        return URI.create("https://" + OmdbSource.HOST + "/?apikey=" + ImdbSearchSource.encode(_apiKey)
                + "&i=" + ImdbSearchSource.encode(imdbId) + "&plot=short");
    }

    /**
     * The limiter every OMDb request goes through: the name search shares it when it uses OMDb
     * too, so search.max_per_minute is a single budget.
     */
    public SearchRateLimiter limiter() {
        return _limiter;
    }

    /** @see #lookup(String) */
    public Details get(String imdbId) {
        return lookup(imdbId).details();
    }

    /**
     * Cached details, else one request, which counts against search.max_per_minute (cache hits do not).
     * When the limit is reached nothing is fetched or cached, so a later call can retry.
     *
     * @param imdbId tt followed by digits
     * @return the details, or none when the id is unknown, is not a movie (series, episode, game),
     * the request failed (logged at WARN, once per distinct message) or the limit was reached
     */
    public Result lookup(String imdbId) {
        if (!ImdbSearchSource.isImdbId(imdbId)) {
            return new Result(null, false);
        }
        SearchCache.Lookup cached = _cache.get(imdbId);
        if (cached.state() == SearchCache.State.HIT) {
            return new Result((Details) cached.value(), false);
        }
        if (cached.state() == SearchCache.State.MISS) {
            return new Result(null, false);
        }
        if (!_limiter.tryAcquire()) {
            if (warnOnceLimited()) {
                logger.info("IMDB details via OMDb: search.max_per_minute reached, details are not fetched until "
                        + "the limit frees up (further occurrences are logged at DEBUG until the next reload)");
            } else {
                logger.debug("IMDB details for {} not fetched: search.max_per_minute reached", imdbId);
            }
            return new Result(null, true);
        }
        Details details;
        try {
            details = fetch(imdbId);
        } catch (IOException e) {
            // Messages are built here and by the fetcher, never with the URI or the key
            warnOnce("IMDB details via OMDb failed: " + e.getMessage());
            return new Result(null, false);
        }
        if (details == null) {
            _cache.putMiss(imdbId);
        } else {
            _cache.putValue(imdbId, details);
        }
        return new Result(details, false);
    }

    /** @throws IOException for an invalid key, a reached limit or a failed request; never with the key */
    Details fetch(String imdbId) throws IOException {
        JsonObject root = JsonUtil.parseObject(_fetcher.get(detailsUri(imdbId), Map.of()), OmdbSource.HOST);
        if ("False".equalsIgnoreCase(JsonUtil.string(root, "Response"))) {
            String error = JsonUtil.string(root, "Error");
            if (error == null || error.contains("not found") || error.contains("Incorrect IMDb ID")) {
                logger.debug("OMDb has no details for {}", imdbId);
                return null;
            }
            // e.g. "Invalid API key!" or "Request limit reached!"
            throw new IOException(OmdbSource.HOST + ": " + (error.length() > 100 ? error.substring(0, 100) : error));
        }
        String type = JsonUtil.string(root, "Type");
        if (!"movie".equalsIgnoreCase(type)) {
            logger.warn("Request for IMDB info for a Tv Show, this is not handled by this plugin. IMDB id:{} ({})",
                    imdbId, type);
            return null;
        }
        return map(root);
    }

    static Details map(JsonObject o) {
        return new Details(
                text(JsonUtil.string(o, "Title")),
                ImdbSearchSource.parseYear(available(JsonUtil.string(o, "Year"))),
                list(JsonUtil.string(o, "Language")),
                list(JsonUtil.string(o, "Country")),
                list(JsonUtil.string(o, "Director")),
                list(JsonUtil.string(o, "Genre")),
                text(JsonUtil.string(o, "Plot")),
                rating(available(JsonUtil.string(o, "imdbRating"))),
                number(available(JsonUtil.string(o, "imdbVotes"))),
                number(available(JsonUtil.string(o, "Runtime"))));
    }

    /** @return null for a missing value or "N/A" */
    private static String available(String value) {
        if (value == null) {
            return null;
        }
        value = value.trim();
        return value.isEmpty() || value.equalsIgnoreCase("N/A") ? null : value;
    }

    /**
     * Same character set as the old /reference scraping (HttpUtils.htmlToString): accents and other
     * non-ASCII characters dropped. OMDb sends plain text, so no HTML is decoded or stripped.
     */
    private static String text(String value) {
        value = available(value);
        if (value == null) {
            return NA;
        }
        value = Normalizer.normalize(value.replace("\n", " "), Normalizer.Form.NFD)
                .replaceAll("\\P{InBasic_Latin}", "").trim();
        return value.isEmpty() ? NA : value;
    }

    /** "English, French" becomes "English|French" */
    private static String list(String value) {
        String t = text(value);
        return t.equals(NA) ? NA : String.join("|", t.split("\\s*,\\s*"));
    }

    /** "8.8" becomes 88, "8" becomes 80 */
    private static Integer rating(String value) {
        if (value == null || !value.matches("\\d{1,2}(\\.\\d)?")) {
            return null;
        }
        int dot = value.indexOf('.');
        return dot < 0 ? Integer.parseInt(value) * 10
                : Integer.parseInt(value.substring(0, dot)) * 10 + (value.charAt(dot + 1) - '0');
    }

    /** "2,345,678" becomes 2345678, "148 min" becomes 148 */
    private static Integer number(String value) {
        if (value == null) {
            return null;
        }
        String digits = value.replaceAll("[,.\\s]", "").replaceAll("\\D.*$", "");
        if (digits.isEmpty() || digits.length() > 9) {
            return null;
        }
        return Integer.valueOf(digits);
    }

    private boolean warnOnceLimited() {
        return _limitWarned.compareAndSet(false, true);
    }

    private void warnOnce(String message) {
        boolean first;
        synchronized (_warned) {
            first = _warned.add(message);
        }
        if (first) {
            logger.warn("{} (further identical failures are not logged until the next reload)", message);
        } else {
            logger.debug(message);
        }
    }

    int warnedMessages() {
        synchronized (_warned) {
            return _warned.size();
        }
    }

    int cacheSize() {
        return _cache.size();
    }
}
