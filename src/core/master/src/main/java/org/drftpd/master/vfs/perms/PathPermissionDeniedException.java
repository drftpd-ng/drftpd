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

import org.drftpd.common.io.PermissionDeniedException;

/**
 * A PermissionDeniedException raised by a perms.conf VFS rule. The message stays internal (logs), the deny
 * reason is the admin written text of the rule (reason=...) and is the only part meant for the client.
 */
@SuppressWarnings("serial")
public class PathPermissionDeniedException extends PermissionDeniedException {
    private final String _denyReason;

    public PathPermissionDeniedException(String message, String denyReason) {
        super(message);
        _denyReason = denyReason;
    }

    public PathPermissionDeniedException(String message, PermissionDecision decision) {
        this(message, decision.denyReason());
    }

    /**
     * @return the reason configured on the denying rule, null when there is none
     */
    public String getDenyReason() {
        return _denyReason;
    }
}
