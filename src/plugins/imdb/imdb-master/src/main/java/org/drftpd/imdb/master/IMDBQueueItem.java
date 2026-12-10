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
package org.drftpd.imdb.master;

import org.drftpd.master.vfs.DirectoryHandle;

/**
 * Work for the {@link IMDBThread}: read the NFO of a directory, or search IMDB by its name.
 *
 * @param dir      the release directory
 * @param kind     what to do
 * @param announce for a name search: announce the result (MKD, PRE)
 */
public record IMDBQueueItem(DirectoryHandle dir, Kind kind, boolean announce) {
    public enum Kind { NFO, SEARCH }
}
