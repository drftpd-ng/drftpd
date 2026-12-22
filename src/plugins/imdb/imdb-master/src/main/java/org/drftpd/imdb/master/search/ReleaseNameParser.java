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

import java.time.Year;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Splits a scene release name such as {@code The.Matrix.1999.REMASTERED.1080p.BluRay.x264-GROUP}
 * into title, year and group (RFC 0002, part 1).
 * <ul>
 * <li>group: the text after the last '-' (when it contains no separator);</li>
 * <li>tags: known tokens (resolution, source, codec, edition, language) plus the configured
 * {@code tag.x} expressions, matched case-insensitively against whole tokens;</li>
 * <li>year: the last token between 1900 and next year that comes before the first tag, so titles
 * containing a number (Blade.Runner.2049.2017, 1917.2019) work. When no year comes before the first
 * tag (a tag word in the title, as in Step.Up.3D.2010), the last year directly followed by a tag or
 * the end of the name is used;</li>
 * <li>title: the tokens before the year, or before the first tag when there is no year.</li>
 * </ul>
 * TV names (S01E02, S01, 1x02, dated episodes) are not parsed: they are TvMaze's job.
 */
public final class ReleaseNameParser {
    private static final Logger logger = LogManager.getLogger(ReleaseNameParser.class);

    static final String DEFAULT_TAGS = "(?i)(?:"
            + "480p|576p|720p|1080p|1080i|2160p|4320p|4k|uhd|"
            + "bluray|blu-ray|bdrip|brrip|bdremux|remux|"
            + "web|web-?dl|web-?rip|hdtv|pdtv|dvdrip|dvdr|dvd|dvd5|dvd9|hddvd|hdrip|"
            + "dvdscr|screener|telesync|telecine|"
            + "xvid|divx|x264|x265|h\\.?264|h\\.?265|hevc|avc|av1|"
            + "repack|rerip|proper|internal|limited|extended|unrated|remastered|dc|uncut|theatrical|imax|"
            + "subbed|dubbed|multi|multisubs|subpack|ac3|dts|aac|truehd|atmos|hdr|hdr10|dovi|"
            + "german|french|truefrench|vff|vfq|spanish|italian|dutch|swedish|danish|norwegian|finnish|"
            + "polish|russian|japanese|korean|chinese|hindi|nordic|"
            + "readnfo|dirfix|nfofix|syncfix|samplefix|proof|3d|hsbs|ntsc)";

    private static final Pattern SEPARATORS = Pattern.compile("[._\\s]+");
    private static final Pattern YEAR = Pattern.compile("(19|20)\\d\\d");
    private static final Pattern TV_TOKEN = Pattern.compile(
            "(?i)s\\d{1,3}(?:e\\d{1,4})*|s\\d{1,3}d\\d{1,2}|\\d{1,2}x\\d{2,3}|e\\d{2,4}");
    private static final Pattern TWO_DIGITS = Pattern.compile("\\d\\d");

    private final List<Pattern> _tags;
    private final List<String> _filters;
    private final int _maxYear;

    public ReleaseNameParser() {
        this(List.of(), List.of(), Year.now().getValue() + 1);
    }

    /**
     * @param extraTags extra tag expressions (tag.x), already compiled
     * @param filters   words to remove from the title (filter.x, regular expressions)
     * @param maxYear   the highest number read as a year (next year in production)
     */
    public ReleaseNameParser(List<Pattern> extraTags, List<String> filters, int maxYear) {
        _tags = new ArrayList<>();
        _tags.add(Pattern.compile(DEFAULT_TAGS));
        _tags.addAll(extraTags);
        _filters = List.copyOf(filters);
        _maxYear = maxYear;
    }

    public Optional<ParsedRelease> parse(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String body = name.trim();
        String group = null;
        int dash = body.lastIndexOf('-');
        if (dash > 0 && dash < body.length() - 1) {
            String tail = body.substring(dash + 1);
            if (!SEPARATORS.matcher(tail).find()) {
                group = tail;
                body = body.substring(0, dash);
            }
        }
        List<String> tokens = new ArrayList<>(Arrays.asList(SEPARATORS.split(body)));
        tokens.removeIf(String::isEmpty);
        if (tokens.isEmpty() || isTv(tokens)) {
            return Optional.empty();
        }

        int firstTag = tokens.size();
        for (int i = 1; i < tokens.size(); i++) {
            if (isTag(tokens.get(i))) {
                firstTag = i;
                break;
            }
        }

        int yearIdx = -1;
        for (int i = 1; i < firstTag; i++) {
            if (isYear(tokens.get(i))) {
                yearIdx = i;
            }
        }
        if (yearIdx < 0) {
            // A tag word inside the title (Step.Up.3D.2010): use the last year followed by a tag or the end
            for (int i = 1; i < tokens.size(); i++) {
                if (isYear(tokens.get(i)) && (i == tokens.size() - 1 || isTag(tokens.get(i + 1)))) {
                    yearIdx = i;
                }
            }
        }

        int titleEnd;
        Integer year = null;
        if (yearIdx > 0) {
            titleEnd = yearIdx;
            year = Integer.valueOf(tokens.get(yearIdx));
        } else if (firstTag < tokens.size()) {
            titleEnd = firstTag;
        } else {
            // Neither a year nor a tag: not a movie release name we can trust
            return Optional.empty();
        }

        String title = applyFilters(String.join(" ", tokens.subList(0, titleEnd)));
        if (!title.matches(".*[\\p{L}\\p{N}].*")) {
            return Optional.empty();
        }
        return Optional.of(new ParsedRelease(title, year, group));
    }

    private boolean isTv(List<String> tokens) {
        for (int i = 0; i < tokens.size(); i++) {
            if (TV_TOKEN.matcher(tokens.get(i)).matches()) {
                return true;
            }
            // Dated episodes: Show.2024.01.31
            if (i + 2 < tokens.size() && isYear(tokens.get(i))
                    && TWO_DIGITS.matcher(tokens.get(i + 1)).matches()
                    && TWO_DIGITS.matcher(tokens.get(i + 2)).matches()) {
                return true;
            }
        }
        return false;
    }

    private boolean isTag(String token) {
        for (Pattern p : _tags) {
            if (p.matcher(token).matches()) {
                return true;
            }
        }
        return false;
    }

    private boolean isYear(String token) {
        return YEAR.matcher(token).matches() && Integer.parseInt(token) <= _maxYear;
    }

    private String applyFilters(String title) {
        String result = title;
        for (String filter : _filters) {
            try {
                result = result.replaceAll("(?i)\\b" + filter + "\\b", "");
            } catch (PatternSyntaxException e) {
                logger.warn("Ignoring invalid filter expression in imdb.conf: {}", e.getDescription());
            }
        }
        return result.replaceAll("\\s{2,}", " ").trim();
    }
}
