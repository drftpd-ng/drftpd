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

import org.drftpd.rulescheck.master.rules.ParsedName.Anchor;
import org.drftpd.rulescheck.master.rules.ParsedName.Tag;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Splits a release name into title, tags and group for the name checks.
 * <ul>
 * <li>group: the text after the last '-', if it has no separator. {@code WEB-DL} at the end of a name is not a group
 * when it is in a vocabulary;</li>
 * <li>tokens: the rest, split on '.' and '_';</li>
 * <li>anchor: the first episode token, or the year. The year is the last one before the first known tag, so a number
 * in the title (Blade.Runner.2049.2017) is not taken for it;</li>
 * <li>tags: the tokens after the anchor, each with the class of the longest vocabulary word it starts.</li>
 * </ul>
 */
final class NameParser {

    private static final Pattern SEPARATOR = Pattern.compile("[._]");
    private static final Pattern EPISODE = Pattern.compile(
            "(?i)s\\d{1,4}(?:-?e\\d{1,4})*|s\\d{1,3}d\\d{1,2}|\\d{1,2}x\\d{2,3}");
    private static final Pattern YEAR = Pattern.compile("(?:19|20)\\d\\d");
    private static final Pattern MONTH = Pattern.compile("0[1-9]|1[0-2]");
    private static final Pattern DAY = Pattern.compile("0[1-9]|[12]\\d|3[01]");

    private NameParser() {
    }

    /** Splits on '.' and '_', without empty parts */
    static String[] split(String text) {
        return Arrays.stream(SEPARATOR.split(text)).filter(s -> !s.isEmpty()).toArray(String[]::new);
    }

    /**
     * @param maxYear the highest number read as a year (next year in production)
     */
    static ParsedName parse(String name, Anchor anchor, Vocabulary vocabulary, int maxYear) {
        String body = name;
        String group = null;
        int dash = name.lastIndexOf('-');
        if (dash > 0 && dash < name.length() - 1) {
            String tail = name.substring(dash + 1);
            if (!SEPARATOR.matcher(tail).find() && !vocabulary.endsWithDashedWord(List.of(split(name)))) {
                group = tail;
                body = name.substring(0, dash);
            }
        }
        List<String> tokens = List.of(split(body));

        int titleEnd = 0;
        int tagStart = 0;
        switch (anchor) {
            case EPISODE -> {
                titleEnd = -1;
                for (int i = 0; i < tokens.size() && titleEnd < 0; i++) {
                    if (EPISODE.matcher(tokens.get(i)).matches()) {
                        titleEnd = i;
                        tagStart = i + 1;
                    } else if (isDate(tokens, i, maxYear)) {
                        titleEnd = i;
                        tagStart = i + 3;
                    }
                }
            }
            case YEAR -> {
                titleEnd = findYear(tokens, vocabulary, maxYear);
                tagStart = titleEnd + 1;
            }
            case NONE -> {
            }
        }
        if (titleEnd < 0) {
            return new ParsedName(name, group, String.join(".", tokens), false, List.of());
        }

        List<Tag> tags = new ArrayList<>();
        for (int i = tagStart; i < tokens.size(); ) {
            Vocabulary.Match match = vocabulary.matchAt(tokens, i);
            int length = match == null ? 1 : match.tokens();
            tags.add(new Tag(String.join(".", tokens.subList(i, i + length)), match == null ? null : match.wordClass()));
            i += length;
        }
        return new ParsedName(name, group, String.join(".", tokens.subList(0, titleEnd)), true, List.copyOf(tags));
    }

    private static int findYear(List<String> tokens, Vocabulary vocabulary, int maxYear) {
        int year = -1;
        for (int i = 1; i < tokens.size() && vocabulary.matchAt(tokens, i) == null; i++) {
            if (isYear(tokens.get(i), maxYear)) {
                year = i;
            }
        }
        if (year < 0) {
            // A vocabulary word in the title (The.Web.2019.1080p): the last year followed by a tag or the end
            for (int i = 1; i < tokens.size(); i++) {
                if (isYear(tokens.get(i), maxYear)
                        && (i == tokens.size() - 1 || vocabulary.matchAt(tokens, i + 1) != null)) {
                    year = i;
                }
            }
        }
        return year;
    }

    private static boolean isYear(String token, int maxYear) {
        return YEAR.matcher(token).matches() && Integer.parseInt(token) <= maxYear;
    }

    private static boolean isDate(List<String> tokens, int i, int maxYear) {
        return i + 2 < tokens.size() && isYear(tokens.get(i), maxYear)
                && MONTH.matcher(tokens.get(i + 1)).matches() && DAY.matcher(tokens.get(i + 2)).matches();
    }
}
