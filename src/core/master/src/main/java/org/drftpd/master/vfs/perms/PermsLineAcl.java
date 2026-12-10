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
package org.drftpd.master.vfs.perms;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.StringTokenizer;

/**
 * The ACL part of a VFS perms.conf line (what follows the path), with its optional deny reason.
 * <p>
 * {@code makedirex <regex> <acl tokens...> [reason="<text>" | reason=<word>]}
 * <p>
 * A reason is recognised only at the end of the line, in one of two forms:
 * <ul>
 * <li>{@code reason="<text>"}: the double quotes open right after {@code reason=} and close at the end of
 * the line, the words in between are joined with one space;</li>
 * <li>{@code reason=<word>}: a single word, the last token of the line.</li>
 * </ul>
 * and only when no word of the reason starts with %, *, -, = or ! (the characters of ACL entries).
 * <p>
 * This cannot change how an existing line is evaluated: a token starting with {@code reason=} was never a
 * valid ACL entry (it never matched anybody, Permission.check() skips it), and the recognised forms only
 * take tokens that also never matched anybody. Any other use of {@code reason=} (e.g.
 * {@code reason=a =siteop}) keeps its old meaning, the tokens stay in the ACL, and a WARN names the line.
 * The path pattern is the token before the ACL, so a pattern containing {@code reason=}, quotes, '=' or '#'
 * is not affected. Nothing is unescaped. An empty text means no reason.
 */
public record PermsLineAcl(ArrayList<String> users, String reason) {

    private static final Logger logger = LogManager.getLogger(PermsLineAcl.class);

    public static final String REASON_PREFIX = "reason=";

    public static final String REASON_SYNTAX = "reason=\"<text>\" up to the end of the line, or reason=<word> as the last"
            + " token, with no word of the text starting with % * - = !";

    public static PermsLineAcl parse(StringTokenizer st) {
        return parse(st, null);
    }

    /**
     * @param where the line, for the WARN logged when reason= is used in a way that is not recognised
     */
    public static PermsLineAcl parse(StringTokenizer st, String where) {
        ArrayList<String> tokens = new ArrayList<>();
        while (st.hasMoreTokens()) {
            tokens.add(st.nextToken());
        }
        int start = -1;
        for (int i = 0; i < tokens.size(); i++) {
            if (tokens.get(i).toLowerCase(Locale.ROOT).startsWith(REASON_PREFIX)) {
                start = i;
                break;
            }
        }
        if (start < 0) {
            return new PermsLineAcl(tokens, null);
        }
        List<String> tail = tokens.subList(start, tokens.size());
        String text = String.join(" ", tail).substring(REASON_PREFIX.length());
        boolean quoted = text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"");
        boolean singleWord = tail.size() == 1;
        boolean aclLikeWord = false;
        for (int i = 1; i < tail.size(); i++) {
            String word = tail.get(i);
            if ("%*-=!".indexOf(word.charAt(0)) >= 0) {
                aclLikeWord = true;
                break;
            }
        }
        if ((!quoted && !singleWord) || aclLikeWord) {
            logger.warn("perms.conf: no deny reason read from '{}', the reason= token stays an ACL entry that"
                    + " matches nobody (as before). Expected {}",
                    (where == null ? "" : where + " ") + String.join(" ", tokens), REASON_SYNTAX);
            return new PermsLineAcl(tokens, null);
        }
        ArrayList<String> users = new ArrayList<>(tokens.subList(0, start));
        return new PermsLineAcl(users, cleanReason(text));
    }

    /**
     * @return the text without one pair of surrounding double quotes and without control characters,
     * null when nothing is left.
     */
    static String cleanReason(String raw) {
        String text = raw.trim();
        if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
            text = text.substring(1, text.length() - 1);
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            sb.append(Character.isISOControl(c) ? ' ' : c);
        }
        text = sb.toString().trim();
        return text.isEmpty() ? null : text;
    }
}
