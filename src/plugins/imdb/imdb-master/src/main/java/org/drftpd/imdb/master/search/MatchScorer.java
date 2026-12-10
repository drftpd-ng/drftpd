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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Scores search hits against a parsed release name (RFC 0002, part 2).
 * <table>
 * <caption>Scoring</caption>
 * <tr><td>type not a movie (TV movie only if allowed)</td><td>rejected</td></tr>
 * <tr><td>normalised titles equal</td><td>+60</td></tr>
 * <tr><td>otherwise word overlap</td><td>0 to +40</td></tr>
 * <tr><td>year equal / one year off / further off or unknown</td><td>+40 / +20 / rejected</td></tr>
 * </table>
 * A hit is used when it reaches the minimum score and no other hit is within {@link #MARGIN} points of it.
 * Without a year in the release name no year points can be earned: a single exact title hit is
 * accepted when {@code acceptWithoutYear} is set, nothing otherwise.
 */
public final class MatchScorer {
    public static final int REJECTED = -1;
    public static final int EXACT_TITLE = 60;
    public static final int MAX_SIMILAR_TITLE = 40;
    public static final int SAME_YEAR = 40;
    public static final int NEAR_YEAR = 20;
    /** Two hits this close (or closer) are ambiguous and nothing is used. */
    public static final int MARGIN = 5;

    public record Match(Candidate candidate, int score) {
    }

    private final int _minScore;
    private final boolean _acceptWithoutYear;
    private final boolean _allowTvMovie;

    public MatchScorer(int minScore, boolean acceptWithoutYear, boolean allowTvMovie) {
        _minScore = minScore;
        _acceptWithoutYear = acceptWithoutYear;
        _allowTvMovie = allowTvMovie;
    }

    public int score(ParsedRelease release, Candidate candidate) {
        if (!Candidate.MOVIE.equals(candidate.type())
                && !(_allowTvMovie && Candidate.TV_MOVIE.equals(candidate.type()))) {
            return REJECTED;
        }
        int score;
        if (TitleNormalizer.sameTitle(release.title(), candidate.title())) {
            score = EXACT_TITLE;
        } else {
            score = (int) Math.floor(TitleNormalizer.similarity(release.title(), candidate.title()) * MAX_SIMILAR_TITLE);
        }
        if (release.year() != null) {
            if (candidate.year() == null) {
                return REJECTED;
            }
            int diff = Math.abs(release.year() - candidate.year());
            if (diff == 0) {
                score += SAME_YEAR;
            } else if (diff == 1) {
                score += NEAR_YEAR;
            } else {
                return REJECTED;
            }
        }
        return score;
    }

    /**
     * @return all hits that were not rejected, best first, one entry per id (its best score)
     */
    public List<Match> rank(ParsedRelease release, List<Candidate> candidates) {
        Map<String, Match> byId = new LinkedHashMap<>();
        for (Candidate c : candidates) {
            if (c.id() == null) {
                continue;
            }
            int s = score(release, c);
            if (s == REJECTED) {
                continue;
            }
            Match old = byId.get(c.id());
            if (old == null || old.score() < s) {
                byId.put(c.id(), new Match(c, s));
            }
        }
        List<Match> ranked = new ArrayList<>(byId.values());
        ranked.sort(Comparator.comparingInt(Match::score).reversed());
        return ranked;
    }

    /**
     * @return the hit to use, or empty when none is good enough or the best ones are too close
     */
    public Optional<Match> select(ParsedRelease release, List<Candidate> candidates) {
        List<Match> ranked = rank(release, candidates);
        if (ranked.isEmpty()) {
            return Optional.empty();
        }
        if (release.year() == null) {
            if (!_acceptWithoutYear) {
                return Optional.empty();
            }
            List<Match> exact = ranked.stream().filter(m -> m.score() >= EXACT_TITLE).toList();
            return exact.size() == 1 ? Optional.of(exact.get(0)) : Optional.empty();
        }
        Match best = ranked.get(0);
        if (best.score() < _minScore) {
            return Optional.empty();
        }
        if (ranked.size() > 1 && ranked.get(1).score() >= best.score() - MARGIN) {
            return Optional.empty();
        }
        return Optional.of(best);
    }
}
