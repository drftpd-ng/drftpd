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
package org.drftpd.links.master.types.sorted;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure helpers of the {@code SORTED} link type: value cleaning and path computation.
 * Nothing here touches the VFS, so all of it is unit-tested.
 */
public final class SortedValues {

    /** Default name of the bucket for releases whose tag is missing or empty. */
    public static final String DEFAULT_UNKNOWN = "Unknown";

    /** Longest value directory name, in UTF-8 bytes (file systems limit names to 255 bytes). */
    public static final int MAX_BYTES = 200;

    /** Most links one release gets in one view (only the language view can have several values). */
    public static final int MAX_VALUES = 5;

    /**
     * Characters never kept in a value: path separators, and characters a Windows file system
     * cannot store (the VFS, links included, is kept as files on the master's disk).
     */
    private static final String REPLACED = "/\\<>:\"|?*";

    private static final Pattern YEAR = Pattern.compile("(?<![0-9])([0-9]{4})(?![0-9])");

    /** Windows reserved device names, alone or followed by an extension. */
    private static final Pattern RESERVED = Pattern.compile("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])([.].*)?");

    private SortedValues() {
    }

    /**
     * Cleans a metadata value for use as one directory name: Unicode NFC, control and format
     * characters dropped, path separators and {@code <>:"|?*} replaced with '-', whitespace runs
     * collapsed to one space, ".." runs reduced to ".", no space, dot or dash at either end
     * (no hidden name), at most {@link #MAX_BYTES} UTF-8 bytes (cut between code points), and
     * Windows reserved names (CON, NUL.txt, com1...) get a '_' after the reserved part.
     *
     * @return the cleaned value, or {@code unknown} when nothing is left
     */
    public static String clean(String raw, String unknown) {
        if (raw == null) {
            return unknown;
        }
        String s = Normalizer.normalize(raw, Normalizer.Form.NFC);
        StringBuilder sb = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> {
            int type = Character.getType(cp);
            if (Character.isISOControl(cp) || Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                sb.append(' ');
            } else if (type == Character.FORMAT || type == Character.SURROGATE
                    || type == Character.PRIVATE_USE || type == Character.UNASSIGNED) {
                // zero-width, bidi overrides, lone surrogates...: dropped
            } else if (REPLACED.indexOf(cp) >= 0) {
                sb.append('-');
            } else {
                sb.appendCodePoint(cp);
            }
        });
        String v = sb.toString().replaceAll(" {2,}", " ").replaceAll("\\.{2,}", ".");
        v = trimEnds(truncate(trimEnds(v), MAX_BYTES));
        if (v.isEmpty()) {
            return unknown;
        }
        Matcher reserved = RESERVED.matcher(v);
        if (reserved.matches()) {
            v = reserved.group(1) + "_" + (reserved.group(2) == null ? "" : reserved.group(2));
        }
        return v;
    }

    /** @return the longest prefix of {@code v} of at most {@code maxBytes} UTF-8 bytes, cut between code points */
    static String truncate(String v, int maxBytes) {
        if (v.getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
            return v;
        }
        int bytes = 0;
        int i = 0;
        while (i < v.length()) {
            int cp = v.codePointAt(i);
            int n = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8).length;
            if (bytes + n > maxBytes) {
                break;
            }
            bytes += n;
            i += Character.charCount(cp);
        }
        return v.substring(0, i);
    }

    /** Removes spaces, dots and dashes at both ends (no hidden name, no name read as an option). */
    private static String trimEnds(String v) {
        int start = 0;
        int end = v.length();
        while (start < end && isTrimmed(v.charAt(start))) {
            start++;
        }
        while (end > start && isTrimmed(v.charAt(end - 1))) {
            end--;
        }
        return v.substring(start, end);
    }

    private static boolean isTrimmed(char c) {
        return c == ' ' || c == '.' || c == '-';
    }

    /**
     * @return the cleaned {@code x.unknown} setting, {@link #DEFAULT_UNKNOWN} when unset or empty after cleaning
     */
    public static String cleanUnknown(String configured) {
        return clean(configured, DEFAULT_UNKNOWN);
    }

    /**
     * @return the first standalone 4-digit number of a tag year ("2024", "2024-05-01"), null if none
     */
    public static String year(String raw) {
        if (raw == null) {
            return null;
        }
        Matcher m = YEAR.matcher(raw);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Cleans raw values, drops duplicates, keeps at most {@link #MAX_VALUES}, and falls back to
     * the unknown bucket when nothing usable is left.
     */
    public static List<String> values(List<String> raws, String unknown) {
        Set<String> out = new LinkedHashSet<>();
        if (raws != null) {
            for (String raw : raws) {
                String v = clean(raw, null);
                if (v != null) {
                    out.add(v);
                    if (out.size() >= MAX_VALUES) {
                        break;
                    }
                }
            }
        }
        if (out.isEmpty()) {
            out.add(unknown);
        }
        return new ArrayList<>(out);
    }

    /**
     * Normalises {@code x.dirname} of a SORTED entry: an absolute path, not the root, no "."
     * or ".." segment, no trailing '/'.
     *
     * @return the normalised path, null if invalid
     */
    public static String baseDir(String dirname) {
        if (dirname == null) {
            return null;
        }
        String d = dirname.trim();
        if (!d.startsWith("/")) {
            return null;
        }
        while (d.length() > 1 && d.endsWith("/")) {
            d = d.substring(0, d.length() - 1);
        }
        if (d.equals("/") || d.contains("//") || d.contains("\\")) {
            return null;
        }
        for (String segment : d.substring(1).split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                return null;
            }
        }
        return d;
    }

    /**
     * Key under which value directory names are compared: NFC then lower case (Locale.ROOT), so
     * "Rock" and "rock" share one directory: the VFS is stored as files on the master's disk, and
     * two names differing only by case would collide on a case-insensitive file system.
     */
    public static String foldKey(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    /** @return the directory holding the links of one value: {@code <base>/<value>} */
    public static String valueDir(String base, String value) {
        return base + "/" + value;
    }

    /** @return the link name from {@code x.linkname}, with ${dirname} and ${section} replaced */
    public static String linkName(String pattern, String releaseName, String section) {
        return pattern.replace("${dirname}", releaseName).replace("${section}", section);
    }

    /** @return the full path of a link: {@code <base>/<value>/<linkname>} */
    public static String linkPath(String base, String value, String pattern, String releaseName, String section) {
        return valueDir(base, value) + "/" + linkName(pattern, releaseName, section);
    }

    /** True if a link target is the directory itself or inside it. */
    public static boolean targets(String linkTarget, String dirPath) {
        return linkTarget.equals(dirPath) || linkTarget.startsWith(dirPath + "/");
    }

    /**
     * @return the target a link must get when {@code oldPath} was renamed/moved to {@code newPath},
     * null if the link does not point into {@code oldPath}
     */
    public static String retarget(String linkTarget, String oldPath, String newPath) {
        if (!targets(linkTarget, oldPath)) {
            return null;
        }
        return newPath + linkTarget.substring(oldPath.length());
    }

    /** True if a rename from {@code fromName} to {@code toName} is a nuke (the name gains the nuke prefix). */
    public static boolean isNuke(String fromName, String toName, String nukePrefix) {
        return toName.startsWith(nukePrefix) && !fromName.startsWith(nukePrefix);
    }
}
