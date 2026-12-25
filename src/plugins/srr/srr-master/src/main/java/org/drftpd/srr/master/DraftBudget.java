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
package org.drftpd.srr.master;

/**
 * Limits the memory of all {@link SrrDraft drafts} of builds that wait for a sample. Uploaders decide on the size of a
 * draft, up to some 60 MiB, and on how many there are.
 */
final class DraftBudget {

    private final long _max;
    private long _used;

    DraftBudget(long maxBytes) {
        _max = maxBytes;
    }

    /**
     * Lets the file keep its draft while it waits, or makes it forget the draft when there is no room for it.
     *
     * @return the bytes to give back with {@link #release(long)} when the wait is over
     */
    synchronized long hold(SrrFile file) {
        long bytes = file.draftBytes();
        if (bytes > _max - _used) {
            file.forgetDraft();
            return 0;
        }
        _used += bytes;
        return bytes;
    }

    synchronized void release(long bytes) {
        _used -= bytes;
    }
}
