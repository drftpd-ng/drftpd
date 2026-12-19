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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Finds the IMDB id of a release from its directory name: parse, cache, rate limit, search, score.
 * Details are not fetched here: the caller hands the id to the existing IMDBParser.
 */
public final class ImdbNameSearch {
    private static final Logger logger = LogManager.getLogger(ImdbNameSearch.class);

    public enum Status {
        /** an id was found (imdbId and score are set) */
        FOUND,
        /** the search ran (or was cached) and found nothing good enough, or failed */
        NOT_FOUND,
        /** search.max_per_minute reached: keep the request queued and try again later */
        RATE_LIMITED,
        /** the name is not a movie release name (TV, no year and no tag, ...) */
        SKIPPED
    }

    public record Outcome(Status status, String imdbId, Integer score) {
        static Outcome of(Status s) {
            return new Outcome(s, null, null);
        }
    }

    private final ReleaseNameParser _parser;
    private final MatchScorer _scorer;
    private final ImdbSearchSource _source;
    private final SearchCache _cache;
    private final SearchRateLimiter _limiter;

    public ImdbNameSearch(ReleaseNameParser parser, MatchScorer scorer, ImdbSearchSource source,
                          SearchCache cache, SearchRateLimiter limiter) {
        _parser = parser;
        _scorer = scorer;
        _source = source;
        _cache = cache;
        _limiter = limiter;
    }

    public Optional<ParsedRelease> parse(String dirName) {
        return _parser.parse(dirName);
    }

    public Outcome search(String dirName) {
        Optional<ParsedRelease> parsed = _parser.parse(dirName);
        if (parsed.isEmpty()) {
            return Outcome.of(Status.SKIPPED);
        }
        return search(parsed.get(), false);
    }

    /**
     * Finds a movie from free text typed by a user (SITE IMDB, !imdb), such as "inception" or
     * "inception 2010". A trailing year (1900-2099, with at least one word before it) is used as the
     * release year; if that finds nothing, the whole text is searched once more without a year (the number
     * may be part of the title, as in "blade runner 2049"). Without a year the best exact title hit is
     * taken (the source's own order breaks ties); with a year the usual scoring applies. Shares the cache
     * and the rate limit with {@link #search(String)}.
     * <p>
     * Note: the 4.x OMDb title search (PR #745) takes the first OMDb hit whose normalised title equals
     * the query, else simply the first hit; here {@link MatchScorer} (min score, ambiguity check) picks,
     * which is stricter and shared with the release-name search.
     *
     * @return SKIPPED when the text has no usable title
     */
    public Outcome searchTitle(String query) {
        Optional<ParsedRelease> parsed = parseQuery(query);
        if (parsed.isEmpty()) {
            return Outcome.of(Status.SKIPPED);
        }
        Outcome outcome = search(parsed.get(), true);
        if (outcome.status() == Status.NOT_FOUND && parsed.get().year() != null) {
            String whole = query.trim().replaceAll("\\s+", " ");
            outcome = search(new ParsedRelease(whole, null, null), true);
        }
        return outcome;
    }

    static Optional<ParsedRelease> parseQuery(String query) {
        if (query == null) {
            return Optional.empty();
        }
        String text = query.trim().replaceAll("\\s+", " ");
        Integer year = null;
        int space = text.lastIndexOf(' ');
        if (space > 0) {
            String last = text.substring(space + 1);
            if (last.matches("(19|20)\\d\\d")) {
                year = Integer.valueOf(last);
                text = text.substring(0, space).trim();
            }
        }
        if (!text.matches(".*[\\p{L}\\p{N}].*")) {
            return Optional.empty();
        }
        return Optional.of(new ParsedRelease(text, year, null));
    }

    private Outcome search(ParsedRelease release, boolean freeText) {
        SearchCache.Lookup cached = _cache.get(release);
        if (cached.state() == SearchCache.State.HIT) {
            return new Outcome(Status.FOUND, cached.imdbId(), cached.score());
        }
        if (cached.state() == SearchCache.State.MISS) {
            return Outcome.of(Status.NOT_FOUND);
        }
        if (!_limiter.tryAcquire()) {
            return Outcome.of(Status.RATE_LIMITED);
        }
        try {
            List<Candidate> candidates = _source.search(release.title(), release.year());
            Optional<MatchScorer.Match> match = freeText && release.year() == null
                    ? bestExactTitle(release, candidates) : _scorer.select(release, candidates);
            if (match.isEmpty()) {
                if (logger.isDebugEnabled()) {
                    List<MatchScorer.Match> ranked = _scorer.rank(release, candidates);
                    logger.debug("No IMDB match for '{}' ({}) via {}: {} hits, best {}", release.title(),
                            release.year(), _source.name(), candidates.size(),
                            ranked.isEmpty() ? "none" : ranked.get(0));
                }
                _cache.putMiss(release);
                return Outcome.of(Status.NOT_FOUND);
            }
            String imdbId = _source.resolveImdbId(match.get().candidate());
            if (!ImdbSearchSource.isImdbId(imdbId)) {
                logger.debug("IMDB match for '{}' via {} has no IMDB id", release.title(), _source.name());
                _cache.putMiss(release);
                return Outcome.of(Status.NOT_FOUND);
            }
            _cache.putHit(release, imdbId, match.get().score());
            return new Outcome(Status.FOUND, imdbId, match.get().score());
        } catch (IOException e) {
            // Messages are built by the sources and the fetcher, never with the URI or the key
            logger.warn("IMDB name search via {} failed for '{}': {}", _source.name(), release.title(), e.getMessage());
            _cache.putMiss(release);
            return Outcome.of(Status.NOT_FOUND);
        }
    }

    private Optional<MatchScorer.Match> bestExactTitle(ParsedRelease release, List<Candidate> candidates) {
        List<MatchScorer.Match> ranked = _scorer.rank(release, candidates);
        if (ranked.isEmpty() || ranked.get(0).score() < MatchScorer.EXACT_TITLE) {
            return Optional.empty();
        }
        return Optional.of(ranked.get(0));
    }
}
