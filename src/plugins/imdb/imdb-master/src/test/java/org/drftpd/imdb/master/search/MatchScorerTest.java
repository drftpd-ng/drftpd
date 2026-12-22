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

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MatchScorerTest {
    private final MatchScorer scorer = new MatchScorer(90, true, false);

    private static Candidate movie(String id, String title, Integer year) {
        return new Candidate(id, title, year, Candidate.MOVIE);
    }

    @Test
    void exactTitleAndYearIs100() {
        ParsedRelease r = new ParsedRelease("The Matrix", 1999, null);
        assertEquals(100, scorer.score(r, movie("tt0133093", "The Matrix", 1999)));
        assertEquals("tt0133093", scorer.select(r, List.of(movie("tt0133093", "The Matrix", 1999),
                movie("tt0234215", "The Matrix Reloaded", 2003))).orElseThrow().candidate().id());
    }

    @Test
    void normalisationIgnoresCasePunctuationAndThe() {
        ParsedRelease r = new ParsedRelease("Mission Impossible Dead Reckoning Part One", 2023, null);
        assertEquals(100, scorer.score(r, movie("tt1", "Mission: Impossible - Dead Reckoning Part One", 2023)));
        assertEquals(100, scorer.score(new ParsedRelease("Fast and Furious", 2009, null), movie("tt2", "Fast & Furious", 2009)));
        assertEquals(100, scorer.score(new ParsedRelease("Schindlers List", 1993, null), movie("tt3", "Schindler's List", 1993)));
        assertEquals(100, scorer.score(new ParsedRelease("Matrix", 1999, null), movie("tt4", "The Matrix", 1999)));
        assertEquals(100, scorer.score(new ParsedRelease("Le Fabuleux Destin d Amelie Poulain", 2001, null),
                movie("tt5", "Le fabuleux destin d'Amélie Poulain", 2001)));
    }

    @Test
    void remakeWithOtherYearIsRejected() {
        ParsedRelease r = new ParsedRelease("Dune", 2021, null);
        assertEquals(MatchScorer.REJECTED, scorer.score(r, movie("tt0087182", "Dune", 1984)));
        assertTrue(scorer.select(r, List.of(movie("tt0087182", "Dune", 1984))).isEmpty());
    }

    @Test
    void yearOffByOneIsBelowDefaultThreshold() {
        ParsedRelease r = new ParsedRelease("Some Movie", 2020, null);
        assertEquals(80, scorer.score(r, movie("tt1", "Some Movie", 2019)));
        assertTrue(scorer.select(r, List.of(movie("tt1", "Some Movie", 2019))).isEmpty());
        assertEquals("tt1", new MatchScorer(80, true, false).select(r, List.of(movie("tt1", "Some Movie", 2019)))
                .orElseThrow().candidate().id());
    }

    @Test
    void twoCandidatesWithSameTitleAndYearAreAmbiguous() {
        ParsedRelease r = new ParsedRelease("The Movie", 2010, null);
        assertTrue(scorer.select(r, List.of(movie("tt1", "The Movie", 2010), movie("tt2", "The Movie", 2010))).isEmpty());
    }

    @Test
    void sameIdTwiceIsNotAmbiguous() {
        ParsedRelease r = new ParsedRelease("The Movie", 2010, null);
        assertEquals("tt1", scorer.select(r, List.of(movie("tt1", "The Movie", 2010), movie("tt1", "Movie, The", 2010)))
                .orElseThrow().candidate().id());
    }

    @Test
    void nonMoviesAreRejected() {
        ParsedRelease r = new ParsedRelease("The Matrix", 1999, null);
        assertEquals(MatchScorer.REJECTED, scorer.score(r, new Candidate("tt9", "The Matrix", 1999, Candidate.OTHER)));
        assertEquals(MatchScorer.REJECTED, scorer.score(r, new Candidate("tt9", "The Matrix", 1999, Candidate.TV_MOVIE)));
        assertEquals(100, new MatchScorer(90, true, true).score(r, new Candidate("tt9", "The Matrix", 1999, Candidate.TV_MOVIE)));
    }

    @Test
    void candidateWithoutYearIsRejectedWhenReleaseHasOne() {
        assertEquals(MatchScorer.REJECTED, scorer.score(new ParsedRelease("X", 2000, null), movie("tt1", "X", null)));
    }

    @Test
    void similarTitleScoresBelowExact() {
        ParsedRelease r = new ParsedRelease("The Matrix", 1999, null);
        int s = scorer.score(r, movie("tt1", "The Matrix Revisited", 1999));
        assertTrue(s >= 40 && s < 100, "score " + s);
        assertTrue(scorer.select(r, List.of(movie("tt1", "The Matrix Revisited", 1999))).isEmpty());
    }

    @Test
    void missingYearNeedsSingleExactHit() {
        ParsedRelease r = new ParsedRelease("Inception", null, null);
        assertEquals("tt1375666", scorer.select(r, List.of(movie("tt1375666", "Inception", 2010),
                movie("tt9", "Inception: The Cobol Job", 2010))).orElseThrow().candidate().id());
        assertTrue(scorer.select(r, List.of(movie("tt1", "Inception", 2010), movie("tt2", "Inception", 1990))).isEmpty());
        assertTrue(new MatchScorer(90, false, false).select(r, List.of(movie("tt1375666", "Inception", 2010))).isEmpty());
    }
}
