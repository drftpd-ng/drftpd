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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Movie details by IMDB id from the OMDb API ({@code ?i=tt...&plot=short}), used when omdb.apikey is
 * set instead of scraping imdb.com/title/tt.../reference, which IMDb answers with a bot challenge
 * (HTTP 202, empty body). Also searches a title for SITE IMDB / !imdb ({@code ?s=...&type=movie}).
 * Values are returned in the formats the IMDB plugin has always stored (see {@link Details}).
 * Only https://www.omdbapi.com is contacted. The API key is never logged.
 * <p>
 * Requests are limited to {@value #MAX_REQUESTS_PER_MINUTE} a minute (details and title searches, cache
 * misses only) so that a burst of NFOs cannot use up the free quota; past the limit {@link Busy} is
 * thrown and nothing is cached. The cache evicts first-in-first-out: when it is full the oldest
 * inserted entries go first, a {@code get} does not refresh an entry.
 * <p>
 * {@link JdkFetcher} and the cache are a 4.x copy of the 5.0 search package code
 * (org.drftpd.imdb.master.search, #697): a fix made in one place must be applied to both.
 */
public final class OmdbDetails {
    private static final Logger logger = LogManager.getLogger(OmdbDetails.class);

    /** imdb.conf key of the OMDb API key */
    public static final String KEY = "omdb.apikey";
    static final String HOST = "www.omdbapi.com";
    /** The plugin's "not available" value for text fields */
    static final String NA = "N|A";
    static final int MAX_ENTRIES = 10000;
    static final long FOUND_MILLIS = TimeUnit.DAYS.toMillis(7);
    static final long NOT_FOUND_MILLIS = TimeUnit.MINUTES.toMillis(60);
    static final Duration TIMEOUT = Duration.ofSeconds(10);
    static final int MAX_BODY = 1024 * 1024;
    /** At most this many requests to OMDb in any 60 seconds */
    static final int MAX_REQUESTS_PER_MINUTE = 30;
    static final long WINDOW_MILLIS = TimeUnit.MINUTES.toMillis(1);

    private static final Pattern KEY_CHARS = Pattern.compile("[A-Za-z0-9._-]{1,512}");
    private static final Pattern IMDB_ID = Pattern.compile("tt\\d{7,10}");
    /** "inception 2010", "inception (2010)": a title followed by a year */
    private static final Pattern TITLE_YEAR = Pattern.compile("^(.*\\S)\\s+[(\\[]?((?:19|20)\\d{2})[)\\]]?$");

    /** The request limit is reached: the lookup was not made and nothing was cached */
    static final class Busy extends RuntimeException {
        Busy() {
            super("OMDb request limit reached", null, false, false);
        }
    }

    /** Fetches a URI; failures are reported without the URI (it carries the API key) */
    @FunctionalInterface
    interface Fetcher {
        /** @return the body of a 200 response */
        String get(URI uri) throws IOException;
    }

    /**
     * Details in the plugin's formats: lists (language, country, genres, director) separated by "|",
     * "N|A" for a missing text, null for a missing number, rating in tenths (8.8 = 88).
     */
    record Details(String title, Integer year, String language, String country, String director,
                   String genres, String plot, Integer rating, Integer votes, Integer runtime) {
    }

    private final String _apiKey;
    private final Fetcher _fetcher;
    private final LongSupplier _clock;
    /** id to details (null value: not found) */
    private final Cache<Details> _details;
    /** search query to id (null value: not found) */
    private final Cache<String> _searches;
    private final Set<String> _warned = new HashSet<>();
    private final int _maxPerMinute;
    /** times of the requests made in the last minute, oldest first */
    private final ArrayDeque<Long> _requests = new ArrayDeque<>();
    /** this object is replaced on each config reload, so this warns once per reload */
    private final OncePerReload _busyWarning = new OncePerReload();

    OmdbDetails(String apiKey, Fetcher fetcher, LongSupplier clock) {
        this(apiKey, fetcher, clock, MAX_REQUESTS_PER_MINUTE);
    }

    OmdbDetails(String apiKey, Fetcher fetcher, LongSupplier clock, int maxPerMinute) {
        _apiKey = apiKey;
        _fetcher = fetcher;
        _clock = clock;
        _maxPerMinute = maxPerMinute;
        _details = new Cache<>(clock);
        _searches = new Cache<>(clock);
    }

    /**
     * @param warn receives one message per problem; never contains the key
     * @return the OMDb source, or null when {@value #KEY} is unset or invalid
     */
    static OmdbDetails fromConfig(Properties cfg, Consumer<String> warn) {
        String key = resolveKey(cfg, warn);
        return key == null ? null : new OmdbDetails(key, new JdkFetcher(), System::currentTimeMillis);
    }

    /** @return the key, or null when unset or invalid (an invalid key is reported by its name only) */
    static String resolveKey(Properties cfg, Consumer<String> warn) {
        String value = cfg.getProperty(KEY);
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        value = value.trim();
        if (!KEY_CHARS.matcher(value).matches()) {
            warn.accept(KEY + " contains characters an API key cannot contain, it is ignored");
            return null;
        }
        return value;
    }

    /** Takes one request from the per-minute budget. @throws Busy when it is used up */
    private void acquire() {
        long now = _clock.getAsLong();
        synchronized (_requests) {
            while (!_requests.isEmpty() && _requests.peekFirst() <= now - WINDOW_MILLIS) {
                _requests.removeFirst();
            }
            if (_requests.size() < _maxPerMinute) {
                _requests.addLast(now);
                return;
            }
        }
        if (_busyWarning.first()) {
            logger.warn("IMDB: OMDb request limit of {} a minute reached, lookups are refused until it drops "
                    + "(logged once until the next reload)", _maxPerMinute);
        } else {
            logger.debug("IMDB: OMDb request limit of {} a minute reached", _maxPerMinute);
        }
        throw new Busy();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    static boolean isImdbId(String id) {
        return id != null && IMDB_ID.matcher(id).matches();
    }

    URI detailsUri(String imdbId) {
        return URI.create("https://" + HOST + "/?apikey=" + encode(_apiKey) + "&i=" + encode(imdbId) + "&plot=short");
    }

    URI searchUri(String title, Integer year) {
        return URI.create("https://" + HOST + "/?apikey=" + encode(_apiKey) + "&s=" + encode(title)
                + "&type=movie" + (year != null ? "&y=" + year : ""));
    }

    /**
     * @param imdbId tt followed by digits
     * @return the details, or null when the id is unknown, is not a movie (series, episode, game) or
     * the request failed (logged at WARN, once per distinct message)
     * @throws Busy when the request limit is reached (not cached)
     */
    Details get(String imdbId) {
        if (!isImdbId(imdbId)) {
            return null;
        }
        Cache.Hit<Details> hit = _details.get(imdbId);
        if (hit != null) {
            return hit.value();
        }
        acquire();
        Details details;
        try {
            details = fetch(imdbId);
        } catch (IOException e) {
            // Messages are built here and by the fetcher, never with the URI or the key
            warnOnce("IMDB details via OMDb failed: " + e.getMessage());
            return null;
        }
        _details.put(imdbId, details);
        return details;
    }

    /** @throws IOException for an invalid key, a reached limit or a failed request; never with the key */
    Details fetch(String imdbId) throws IOException {
        JsonObject root = parseObject(_fetcher.get(detailsUri(imdbId)));
        if ("False".equalsIgnoreCase(string(root, "Response"))) {
            String error = string(root, "Error");
            if (error == null || error.contains("not found") || error.contains("Incorrect IMDb ID")) {
                logger.debug("OMDb has no details for {}", imdbId);
                return null;
            }
            // e.g. "Invalid API key!" or "Request limit reached!"
            throw new IOException(HOST + ": " + shorten(error));
        }
        String type = string(root, "Type");
        if (!"movie".equalsIgnoreCase(type)) {
            logger.warn("Request for IMDB info for a Tv Show, this is not handled by this plugin. IMDB id:{} ({})",
                    imdbId, type);
            return null;
        }
        return map(root);
    }

    /**
     * Title search for SITE IMDB / !imdb. A trailing year ("inception 2010") is sent as y=; if OMDb
     * finds nothing with it, the whole text is searched once more without a year (the number may be
     * part of the title, as in "blade runner 2049").
     *
     * @return the IMDB id of the best match (see {@link #pick}), or null
     * @throws Busy when the request limit is reached (not cached)
     */
    String searchId(String query) {
        if (query == null || query.isBlank()) {
            return null;
        }
        query = query.trim().replaceAll("\\s+", " ");
        Matcher m = TITLE_YEAR.matcher(query);
        String id;
        if (m.matches()) {
            id = searchOnce(m.group(1), Integer.valueOf(m.group(2)));
            if (id == null) {
                id = searchOnce(query, null);
            }
        } else {
            id = searchOnce(query, null);
        }
        return id;
    }

    private String searchOnce(String title, Integer year) {
        String cacheKey = normalize(title) + "|" + (year == null ? "" : year);
        Cache.Hit<String> hit = _searches.get(cacheKey);
        if (hit != null) {
            return hit.value();
        }
        acquire();
        String id;
        try {
            JsonObject root = parseObject(_fetcher.get(searchUri(title, year)));
            if ("False".equalsIgnoreCase(string(root, "Response"))) {
                String error = string(root, "Error");
                if (error == null || error.contains("not found") || error.contains("Too many results")) {
                    logger.debug("OMDb found no movie for the search '{}' ({})", title, error);
                    id = null;
                } else {
                    throw new IOException(HOST + ": " + shorten(error));
                }
            } else {
                JsonElement results = root.get("Search");
                id = pick(results != null && results.isJsonArray() ? results.getAsJsonArray() : new JsonArray(),
                        title);
            }
        } catch (IOException e) {
            warnOnce("IMDB search via OMDb failed: " + e.getMessage());
            return null;
        }
        _searches.put(cacheKey, id);
        return id;
    }

    /**
     * Picks the result conservatively: among the movies with a valid IMDB id, the first (OMDb order)
     * whose title equals the searched title once both are normalized (case, accents, punctuation);
     * if none does, the first movie, as the old imdb.com/find scraping took the first hit.
     *
     * @return the IMDB id, or null when there is no usable result
     */
    static String pick(JsonArray results, String title) {
        String wanted = normalize(title);
        String first = null;
        for (JsonElement e : results) {
            if (!e.isJsonObject()) {
                continue;
            }
            JsonObject o = e.getAsJsonObject();
            String id = string(o, "imdbID");
            String type = string(o, "Type");
            if (!isImdbId(id) || (type != null && !"movie".equalsIgnoreCase(type))) {
                continue;
            }
            if (normalize(string(o, "Title")).equals(wanted)) {
                return id;
            }
            if (first == null) {
                first = id;
            }
        }
        return first;
    }

    /** Lower case ASCII letters and digits separated by single spaces */
    static String normalize(String title) {
        if (title == null) {
            return "";
        }
        return Normalizer.normalize(title, Normalizer.Form.NFD).replaceAll("\\P{InBasic_Latin}", "")
                .toLowerCase(Locale.ROOT).replace("&", " and ").replaceAll("[^a-z0-9]+", " ").trim();
    }

    static Details map(JsonObject o) {
        return new Details(
                text(string(o, "Title")),
                parseYear(available(string(o, "Year"))),
                list(string(o, "Language")),
                list(string(o, "Country")),
                list(string(o, "Director")),
                list(string(o, "Genre")),
                text(string(o, "Plot")),
                rating(available(string(o, "imdbRating"))),
                number(available(string(o, "imdbVotes"))),
                runtime(available(string(o, "Runtime"))));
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
     * Same character set as the /reference scraping (HttpUtils.htmlToString): accents and other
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

    /** "2010" and "2010-2012" become 2010 */
    private static Integer parseYear(String value) {
        if (value == null || value.length() < 4) {
            return null;
        }
        String y = value.substring(0, 4);
        return y.chars().allMatch(Character::isDigit) ? Integer.valueOf(y) : null;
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

    private static final Pattern RUNTIME = Pattern.compile(
            "^(?:(\\d{1,3})\\s*h(?:ours?|rs?)?)?\\s*(?:(\\d{1,4})\\s*m(?:in(?:ute)?s?)?)?$", Pattern.CASE_INSENSITIVE);

    /**
     * Minutes, the unit the plugin has always stored (the /reference scraping read "(148 min)"):
     * "148 min", "2 h 28 min", "2h" and "90 min" become 148, 148, 120 and 90; a bare number is minutes.
     *
     * @return the minutes, or null when the text is not a runtime
     */
    static Integer runtime(String value) {
        if (value == null) {
            return null;
        }
        value = value.trim();
        if (value.matches("\\d{1,5}")) {
            return Integer.valueOf(value);
        }
        Matcher m = RUNTIME.matcher(value);
        if (value.isEmpty() || !m.matches()) {
            return null;
        }
        int hours = m.group(1) == null ? 0 : Integer.parseInt(m.group(1));
        int minutes = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
        return hours * 60 + minutes;
    }

    /** "2,345,678" becomes 2345678 (votes) */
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

    private static String shorten(String error) {
        return error.length() > 100 ? error.substring(0, 100) : error;
    }

    private static JsonObject parseObject(String body) throws IOException {
        try {
            JsonElement e = JsonParser.parseString(body);
            if (!e.isJsonObject()) {
                throw new IOException(HOST + ": unexpected JSON");
            }
            return e.getAsJsonObject();
        } catch (JsonParseException | IllegalStateException e) {
            throw new IOException(HOST + ": invalid JSON");
        }
    }

    private static String string(JsonObject o, String member) {
        JsonElement e = o.get(member);
        if (e == null || e.isJsonNull() || !e.isJsonPrimitive()) {
            return null;
        }
        return e.getAsString();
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
        return _details.size();
    }

    /**
     * Small expiring cache: found values for 7 days, not found for 60 minutes, at most 10000 entries,
     * evicted first-in-first-out (a get does not reorder)
     */
    private static final class Cache<V> {
        record Hit<V>(V value) {
        }

        private record Entry<V>(V value, long expires) {
        }

        private final LinkedHashMap<String, Entry<V>> _map = new LinkedHashMap<>();
        private final LongSupplier _clock;

        Cache(LongSupplier clock) {
            _clock = clock;
        }

        synchronized Hit<V> get(String key) {
            Entry<V> e = _map.get(key);
            if (e == null) {
                return null;
            }
            if (e.expires() > _clock.getAsLong()) {
                return new Hit<>(e.value());
            }
            _map.remove(key);
            return null;
        }

        synchronized void put(String key, V value) {
            long now = _clock.getAsLong();
            _map.remove(key);
            _map.put(key, new Entry<>(value, now + (value == null ? NOT_FOUND_MILLIS : FOUND_MILLIS)));
            if (_map.size() > MAX_ENTRIES) {
                _map.values().removeIf(e -> e.expires() <= now);
                Iterator<Map.Entry<String, Entry<V>>> it = _map.entrySet().iterator();
                while (_map.size() > MAX_ENTRIES && it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
        }

        synchronized int size() {
            return _map.size();
        }
    }

    /**
     * java.net.http fetcher: https to {@value #HOST} only, no redirects, an overall deadline of
     * {@link #TIMEOUT} (connection, headers and body) and a body of at most {@link #MAX_BODY} bytes.
     * Error messages never contain the URI.
     */
    static final class JdkFetcher implements Fetcher {
        private static final ExecutorService BODY_READERS = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "IMDB OMDb body reader");
            t.setDaemon(true);
            return t;
        });

        private static final class Shared {
            static final HttpClient CLIENT = HttpClient.newBuilder()
                    .connectTimeout(TIMEOUT)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
        }

        @Override
        public String get(URI uri) throws IOException {
            if (!"https".equals(uri.getScheme()) || !HOST.equals(uri.getHost())) {
                throw new IOException("refusing to contact host " + uri.getHost());
            }
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(TIMEOUT)
                    .header("Accept", "application/json")
                    .header("User-Agent", "DrFTPD")
                    .GET()
                    .build();
            HttpResponse<InputStream> response = await(
                    Shared.CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()), deadline, null);
            try (InputStream in = response.body()) {
                if (response.statusCode() != 200) {
                    throw new IOException(HOST + ": HTTP " + response.statusCode());
                }
                CompletableFuture<byte[]> body = CompletableFuture.supplyAsync(() -> {
                    try {
                        return readCapped(in, MAX_BODY);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }, BODY_READERS);
                return new String(await(body, deadline, in), StandardCharsets.UTF_8);
            }
        }

        /** Waits until the deadline; on timeout cancels and closes the body stream to end a blocked read */
        private static <T> T await(CompletableFuture<T> future, long deadline, InputStream toClose)
                throws IOException {
            try {
                return future.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                if (toClose != null) {
                    toClose.close();
                }
                throw new IOException(HOST + ": timed out");
            } catch (InterruptedException e) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                throw new IOException(HOST + ": interrupted");
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() instanceof UncheckedIOException u ? u.getCause() : e.getCause();
                if (cause instanceof BodyTooLargeException) {
                    throw new IOException(HOST + ": response too large");
                }
                // Never pass the original message on: it may contain the URI and so the API key
                throw new IOException(HOST + ": " + (cause == null ? "error" : cause.getClass().getSimpleName()));
            }
        }
    }

    static final class BodyTooLargeException extends IOException {
        BodyTooLargeException() {
            super("response too large");
        }
    }

    /** Reads the stream, refusing it as soon as it is longer than max bytes */
    static byte[] readCapped(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buffer)) != -1) {
            total += n;
            if (total > max) {
                throw new BodyTooLargeException();
            }
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }
}
