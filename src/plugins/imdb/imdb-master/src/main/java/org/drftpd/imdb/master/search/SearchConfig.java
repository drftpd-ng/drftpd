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

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * The search.* settings of imdb.conf (RFC 0002). Fails closed: when search.enabled=true but a
 * setting is invalid or no usable source is configured, a warning naming the key is reported and the
 * name search stays off. API keys are never part of a warning or of {@link #toString()}.
 */
public final class SearchConfig {
    public static final String ENABLED = "search.enabled";
    public static final String SOURCE = "search.source";
    public static final String OMDB_KEY = "search.omdb.apikey";
    public static final String TMDB_KEY = "search.tmdb.apikey";
    public static final String MIN_SCORE = "search.min_score";
    public static final String ACCEPT_WITHOUT_YEAR = "search.accept_without_year";
    public static final String TV_MOVIE = "search.tvmovie";
    public static final String MAX_PER_MINUTE = "search.max_per_minute";
    public static final String CACHE_DAYS = "search.cache.days";
    public static final String CACHE_FAILED_MINUTES = "search.cache.failed_minutes";
    public static final String TIMEOUT = "search.timeout";
    public static final String TAG = "tag.";

    private static final Pattern KEY_CHARS = Pattern.compile("[A-Za-z0-9._-]{1,512}");

    private boolean _enabled;
    private String _source;
    private String _apiKey;
    private int _minScore = 90;
    private boolean _acceptWithoutYear;
    private boolean _allowTvMovie;
    private int _maxPerMinute = 30;
    private int _cacheDays = 7;
    private int _failedMinutes = 60;
    private int _timeoutSeconds = 10;
    private final List<Pattern> _tags = new ArrayList<>();

    private SearchConfig() {
    }

    /** @return a configuration with the name search off */
    public static SearchConfig disabled() {
        return new SearchConfig();
    }

    /**
     * @param cfg  the contents of imdb.conf
     * @param warn receives one message per problem; never contains an API key
     */
    public static SearchConfig parse(Properties cfg, Consumer<String> warn) {
        SearchConfig c = new SearchConfig();
        Boolean enabled = bool(cfg, ENABLED, false, warn);
        if (enabled == null || !enabled) {
            return c;
        }
        boolean ok = true;
        Integer minScore = integer(cfg, MIN_SCORE, 90, 1, 100, warn);
        Integer perMinute = integer(cfg, MAX_PER_MINUTE, 30, 1, 1000, warn);
        Integer cacheDays = integer(cfg, CACHE_DAYS, 7, 0, 365, warn);
        Integer failed = integer(cfg, CACHE_FAILED_MINUTES, 60, 0, 10080, warn);
        Integer timeout = integer(cfg, TIMEOUT, 10, 1, 60, warn);
        Boolean noYear = bool(cfg, ACCEPT_WITHOUT_YEAR, false, warn);
        Boolean tvMovie = bool(cfg, TV_MOVIE, false, warn);
        if (minScore == null || perMinute == null || cacheDays == null || failed == null || timeout == null
                || noYear == null || tvMovie == null) {
            ok = false;
        } else {
            c._minScore = minScore;
            c._maxPerMinute = perMinute;
            c._cacheDays = cacheDays;
            c._failedMinutes = failed;
            c._timeoutSeconds = timeout;
            c._acceptWithoutYear = noYear;
            c._allowTvMovie = tvMovie;
        }
        for (int i = 1; ; i++) {
            String tag = cfg.getProperty(TAG + i);
            if (tag == null) {
                break;
            }
            try {
                c._tags.add(Pattern.compile("(?i)(?:" + tag.trim() + ")"));
            } catch (PatternSyntaxException e) {
                warn.accept(TAG + i + " is not a valid regular expression");
                ok = false;
            }
        }

        String omdbKey = key(cfg, OMDB_KEY, warn);
        String tmdbKey = key(cfg, TMDB_KEY, warn);
        if (omdbKey == INVALID || tmdbKey == INVALID) {
            ok = false;
        }
        String source = cfg.getProperty(SOURCE, "").trim().toLowerCase(Locale.ROOT);
        switch (source) {
            case "" -> {
                if (omdbKey != null && omdbKey != INVALID) {
                    c._source = OmdbSource.NAME;
                    c._apiKey = omdbKey;
                } else if (tmdbKey != null && tmdbKey != INVALID) {
                    c._source = TmdbSource.NAME;
                    c._apiKey = tmdbKey;
                } else {
                    warn.accept(ENABLED + "=true but " + SOURCE + " is not set and neither " + OMDB_KEY
                            + " nor " + TMDB_KEY + " is set, IMDB name search stays disabled");
                    ok = false;
                }
            }
            case OmdbSource.NAME -> {
                c._source = OmdbSource.NAME;
                c._apiKey = omdbKey;
                if (omdbKey == null) {
                    warn.accept(SOURCE + "=omdb needs " + OMDB_KEY + ", IMDB name search stays disabled");
                    ok = false;
                }
            }
            case TmdbSource.NAME -> {
                c._source = TmdbSource.NAME;
                c._apiKey = tmdbKey;
                if (tmdbKey == null) {
                    warn.accept(SOURCE + "=tmdb needs " + TMDB_KEY + ", IMDB name search stays disabled");
                    ok = false;
                }
            }
            case SuggestSource.NAME -> c._source = SuggestSource.NAME;
            default -> {
                warn.accept(SOURCE + " must be omdb, tmdb or suggest");
                ok = false;
            }
        }
        if (!ok || c._apiKey == INVALID) {
            return new SearchConfig();
        }
        c._enabled = true;
        return c;
    }

    private static final String INVALID = new String("invalid");

    /** @return true for the marker {@link #key} returns for a value that cannot be an API key */
    static boolean isInvalid(String key) {
        return key == INVALID;
    }

    static String key(Properties cfg, String name, Consumer<String> warn) {
        String value = cfg.getProperty(name);
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        value = value.trim();
        if (!KEY_CHARS.matcher(value).matches()) {
            warn.accept(name + " contains characters an API key cannot contain");
            return INVALID;
        }
        return value;
    }

    private static Boolean bool(Properties cfg, String name, boolean def, Consumer<String> warn) {
        String value = cfg.getProperty(name);
        if (value == null || value.trim().isEmpty()) {
            return def;
        }
        value = value.trim();
        if (value.equalsIgnoreCase("true")) {
            return true;
        }
        if (value.equalsIgnoreCase("false")) {
            return false;
        }
        warn.accept(name + " must be true or false");
        return null;
    }

    static Integer integer(Properties cfg, String name, int def, int min, int max, Consumer<String> warn) {
        String value = cfg.getProperty(name);
        if (value == null || value.trim().isEmpty()) {
            return def;
        }
        try {
            int v = Integer.parseInt(value.trim());
            if (v >= min && v <= max) {
                return v;
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        warn.accept(name + " must be a number from " + min + " to " + max);
        return null;
    }

    /**
     * @return the configured source, or null when the search is disabled
     */
    public ImdbSearchSource createSource(HttpFetcher fetcher) {
        if (!_enabled) {
            return null;
        }
        return switch (_source) {
            case OmdbSource.NAME -> new OmdbSource(_apiKey, fetcher);
            case TmdbSource.NAME -> new TmdbSource(_apiKey, fetcher);
            default -> new SuggestSource(fetcher);
        };
    }

    /** @return the production fetcher, limited to the host of the configured source */
    public HttpFetcher createFetcher() {
        String host = switch (_source == null ? "" : _source) {
            case OmdbSource.NAME -> OmdbSource.HOST;
            case TmdbSource.NAME -> TmdbSource.HOST;
            default -> SuggestSource.HOST;
        };
        return new JdkHttpFetcher(Duration.ofSeconds(_timeoutSeconds), Set.of(host));
    }

    public boolean isEnabled() {
        return _enabled;
    }

    public String getSource() {
        return _source;
    }

    public int getMinScore() {
        return _minScore;
    }

    public boolean acceptWithoutYear() {
        return _acceptWithoutYear;
    }

    public boolean allowTvMovie() {
        return _allowTvMovie;
    }

    public int getMaxPerMinute() {
        return _maxPerMinute;
    }

    public int getCacheDays() {
        return _cacheDays;
    }

    public int getFailedCacheMinutes() {
        return _failedMinutes;
    }

    public int getTimeoutSeconds() {
        return _timeoutSeconds;
    }

    public List<Pattern> getTags() {
        return List.copyOf(_tags);
    }

    @Override
    public String toString() {
        return "SearchConfig[enabled=" + _enabled + ", source=" + _source + ", minScore=" + _minScore
                + ", acceptWithoutYear=" + _acceptWithoutYear + ", tvMovie=" + _allowTvMovie
                + ", maxPerMinute=" + _maxPerMinute + ", cacheDays=" + _cacheDays
                + ", failedMinutes=" + _failedMinutes + ", timeout=" + _timeoutSeconds + "s]";
    }
}
