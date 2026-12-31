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
package org.drftpd.rulescheck.master;

import org.drftpd.master.vfs.DirectoryHandle;

/**
 * Who nukes releases for this plugin: the autonuke plugin.
 */
interface Nuker {

    /** @return why this release cannot be nuked, null if it can */
    String unavailable(DirectoryHandle release);

    /** Has the release checked by the RulesCheck type of autonuke.conf, which nukes it after its delay */
    void queue(DirectoryHandle release);

    boolean isQueued(String path);

    /** @param listener run after a user removed releases from the queue (SITE DELQUEUE), null for none */
    default void onRemoval(Runnable listener) {
    }
}
