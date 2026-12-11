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

import org.drftpd.master.permissions.PathPermission;

/**
 * Result of a VFS path permission check.
 *
 * @param allowed     the answer checkPathPermission() gives
 * @param matchedRule the perms.conf rule that decided, null when no rule matched (defaults applied)
 */
public record PermissionDecision(boolean allowed, PathPermission matchedRule) {

    /**
     * @return the admin written reason of the rule that denied the action, null when the action is allowed,
     * when no rule matched, or when the rule has no reason. Safe to show to the client.
     */
    public String denyReason() {
        if (allowed || matchedRule == null) {
            return null;
        }
        return matchedRule.getDenyReason();
    }
}
