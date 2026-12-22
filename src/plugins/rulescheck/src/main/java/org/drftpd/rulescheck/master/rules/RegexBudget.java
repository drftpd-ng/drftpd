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
package org.drftpd.rulescheck.master.rules;

import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Runs the regular expressions of one check with a time limit. Release names are chosen by users and a Java regular
 * expression can backtrack for a very long time on the wrong input, so each expression is stopped after a limit, and
 * all expressions of the check together after {@value #TOTAL_FACTOR} times that limit.
 */
public final class RegexBudget {

    /** Longest text a regular expression is run on */
    static final int MAX_INPUT = 512;

    static final int TOTAL_FACTOR = 10;

    /** The expression could not be evaluated */
    @SuppressWarnings("serial")
    public static final class NoResultException extends Exception {
        NoResultException(String message) {
            super(message);
        }
    }

    @SuppressWarnings("serial")
    private static final class TimeoutError extends RuntimeException {
        TimeoutError() {
            super(null, null, false, false);
        }
    }

    private final long _limitNanos;
    private final long _totalDeadline;

    public RegexBudget(int limitMillis) {
        _limitNanos = TimeUnit.MILLISECONDS.toNanos(limitMillis);
        _totalDeadline = System.nanoTime() + TOTAL_FACTOR * _limitNanos;
    }

    /** @return whether the pattern matches somewhere in the text */
    public boolean find(Pattern pattern, String text) throws NoResultException {
        return run(pattern, text, false);
    }

    /** @return whether the pattern matches the whole text */
    public boolean matches(Pattern pattern, String text) throws NoResultException {
        return run(pattern, text, true);
    }

    private boolean run(Pattern pattern, String text, boolean whole) throws NoResultException {
        if (text.length() > MAX_INPUT) {
            throw new NoResultException("longer than " + MAX_INPUT + " characters");
        }
        long deadline = System.nanoTime() + _limitNanos;
        if (_totalDeadline - deadline < 0) {
            deadline = _totalDeadline;
        }
        try {
            var matcher = pattern.matcher(new TimedText(text, deadline));
            return whole ? matcher.matches() : matcher.find();
        } catch (TimeoutError e) {
            throw new NoResultException("regular expression stopped after its time limit");
        } catch (StackOverflowError e) {
            throw new NoResultException("regular expression too complex");
        }
    }

    /** The matcher reads every character through charAt, which looks at the clock now and then */
    private static final class TimedText implements CharSequence {
        private final String _text;
        private final long _deadline;
        private int _reads;

        TimedText(String text, long deadline) {
            _text = text;
            _deadline = deadline;
        }

        @Override
        public char charAt(int index) {
            if ((_reads++ & 0xFF) == 0 && System.nanoTime() - _deadline > 0) {
                throw new TimeoutError();
            }
            return _text.charAt(index);
        }

        @Override
        public int length() {
            return _text.length();
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return _text.subSequence(start, end);
        }

        @Override
        public String toString() {
            return _text;
        }
    }
}
