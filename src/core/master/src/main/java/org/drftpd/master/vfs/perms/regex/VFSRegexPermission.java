/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 3
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.master.vfs.perms.regex;

import org.drftpd.master.permissions.RegexPathPermission;
import org.drftpd.master.vfs.perms.PermsLineAcl;
import org.drftpd.master.vfs.perms.VFSPermHandler;

import java.util.HashMap;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.regex.Pattern;

/**
 * Handles Regex Permissions.
 *
 * @author fr0w
 * @version $Id$
 */
public class VFSRegexPermission extends VFSPermHandler {
    public void handle(String directive, StringTokenizer st) {
        Pattern p = Pattern.compile(st.nextToken(), Pattern.CASE_INSENSITIVE);
        PermsLineAcl acl = PermsLineAcl.parse(st, directive + " " + p.pattern());
        RegexPathPermission perm = new RegexPathPermission(p, acl.users());
        perm.setDenyReason(acl.reason());
        addPermission(directive, perm);
    }

    @Override
    public Map<String, String> getDirectives() {
        // Map.of takes at most 10 entries
        Map<String, String> directives = new HashMap<>(Map.of("upload", "uploadex",
                "makedir", "makedirex",
                "delete", "deleteex",
                "deleteown", "deleteownex",
                "rename", "renameex",
                "renameown", "renameownex",
                "privpath", "privpathex",
                "download", "downloadex",
                "wipe", "wipeex"));
        directives.put("filetime", "filetimeex");
        directives.put("filetimeown", "filetimeownex");
        return directives;
    }

    @Override
    public int getPriority() {
        return 1;
    }
}
