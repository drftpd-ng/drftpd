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
package org.drftpd.common.util;

import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Shell style wildcards, as used for paths, file names and host masks in the configuration.
 * <ul>
 * <li><b>*</b> any number of characters, also none</li>
 * <li><b>?</b> exactly one character</li>
 * <li><b>[abc]</b>, <b>[a-z]</b> one of these characters</li>
 * <li><b>[!abc]</b>, <b>[^abc]</b> one character that is none of these</li>
 * <li><b>\</b> before one of <b>* ? [ ]</b> makes it an ordinary character, any other backslash is a backslash</li>
 * </ul>
 * A <b>]</b> right after the opening bracket (or after its ! or ^) belongs to the set. Everything else stands for
 * itself. <b>*</b> and <b>?</b> also match a slash, but not a line break unless {@link Pattern#DOTALL} is given.
 */
public final class GlobPattern {
    private static final String WILDCARDS = "*?[]";
    private static final String REGEX_SYNTAX = "\\.+|(){}^$*?[";

    private GlobPattern() {
    }

    /**
     * @throws PatternSyntaxException if a set is not closed or has a range that goes backwards
     */
    public static Pattern compile(String glob) {
        return compile(glob, 0);
    }

    /**
     * @param flags the match flags of {@link Pattern#compile(String, int)}
     *
     * @throws PatternSyntaxException if a set is not closed or has a range that goes backwards
     */
    public static Pattern compile(String glob, int flags) {
        return Pattern.compile(toRegex(glob), flags);
    }

    /**
     * @return true if the glob matches all of the text
     */
    public static boolean matches(String glob, CharSequence text) {
        return compile(glob).matcher(text).matches();
    }

    private static String toRegex(String glob) {
        StringBuilder regex = new StringBuilder(glob.length() + 16);
        int pos = 0;
        while (pos < glob.length()) {
            char c = glob.charAt(pos);
            if (c == '[') {
                pos = appendSet(glob, pos, regex);
                continue;
            }
            if (c == '*') {
                regex.append(".*");
            } else if (c == '?') {
                regex.append('.');
            } else if (isEscape(glob, pos)) {
                pos++;
                regex.append('\\').append(glob.charAt(pos));
            } else {
                if (REGEX_SYNTAX.indexOf(c) >= 0) {
                    regex.append('\\');
                }
                regex.append(c);
            }
            pos++;
        }
        return regex.toString();
    }

    /**
     * Appends the set that opens at the given position. A set may hold other sets, as in the regular expressions of
     * Java. A set that is never closed is appended as it is, so that Pattern.compile() refuses it.
     *
     * @return the position after the set
     */
    private static int appendSet(String glob, int open, StringBuilder regex) {
        int pos = open;
        int depth = 0;
        do {
            char c = glob.charAt(pos);
            if (c == '[') {
                depth++;
                regex.append(c);
                if (pos + 1 < glob.length() && (glob.charAt(pos + 1) == '!' || glob.charAt(pos + 1) == '^')) {
                    pos++;
                    regex.append('^');
                }
                if (pos + 1 < glob.length() && glob.charAt(pos + 1) == ']') {
                    pos++;
                    regex.append(']');
                }
            } else if (isEscape(glob, pos)) {
                pos++;
                regex.append(c).append(glob.charAt(pos));
            } else if (c == '\\') {
                regex.append("\\\\");
            } else {
                if (c == ']') {
                    depth--;
                }
                regex.append(c);
            }
            pos++;
        } while (depth > 0 && pos < glob.length());
        return pos;
    }

    private static boolean isEscape(String glob, int pos) {
        return glob.charAt(pos) == '\\' && pos + 1 < glob.length() && WILDCARDS.indexOf(glob.charAt(pos + 1)) >= 0;
    }
}
