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

import java.util.ArrayList;
import java.util.Locale;
import java.util.StringTokenizer;

/**
 * The ACL part of a VFS perms.conf line (what follows the path), with its optional deny reason.
 * <p>
 * {@code makedirex <regex> <acl tokens...> [reason=<text up to the end of the line>]}
 * <p>
 * The reason starts at the first ACL token that begins with {@code reason=} (any case). Such a token
 * could never be a valid ACL entry (those start with %, *, -, = or !), and the path pattern is always the
 * token before the ACL, so a pattern containing {@code reason=}, quotes, '=' or '#' is not affected.
 * Everything after {@code reason=} up to the end of the line is the text, tokens joined with one space.
 * One pair of surrounding double quotes is removed, nothing else is unescaped.
 * An empty text means no reason.
 */
public record PermsLineAcl(ArrayList<String> users, String reason) {

    public static final String REASON_PREFIX = "reason=";

    public static PermsLineAcl parse(StringTokenizer st) {
        ArrayList<String> users = new ArrayList<>();
        StringBuilder reason = null;
        while (st.hasMoreTokens()) {
            String token = st.nextToken();
            if (reason != null) {
                reason.append(' ').append(token);
            } else if (token.toLowerCase(Locale.ROOT).startsWith(REASON_PREFIX)) {
                reason = new StringBuilder(token.substring(REASON_PREFIX.length()));
            } else {
                users.add(token);
            }
        }
        return new PermsLineAcl(users, reason == null ? null : cleanReason(reason.toString()));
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
