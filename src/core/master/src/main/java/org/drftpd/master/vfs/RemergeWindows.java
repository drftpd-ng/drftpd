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
package org.drftpd.master.vfs;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The remerges whose directory listings can still be processed: from the start of a slave's remerge until its remerge
 * queue is drained, or the slave goes offline. Names renamed, moved out of or deleted from a directory are only recorded while one
 * is open (a listing older than the move can only come from one), and are dropped when no open remerge needs them,
 * so renames outside a remerge keep nothing in memory.
 */
public final class RemergeWindows {

    private static final Object LOCK = new Object();
    // slave name -> when its remerge started (master clock)
    private static final Map<String, Long> OPEN = new HashMap<>();
    // directories holding moved-away records
    private static final Set<VirtualFileSystemDirectory> DIRECTORIES = new HashSet<>();

    private RemergeWindows() {
    }

    /**
     * A remerge of the slave started at the given time (master clock).
     */
    public static void open(String slave, long startedAt) {
        synchronized (LOCK) {
            OPEN.put(slave, startedAt);
        }
    }

    /**
     * The remerge of the slave is over (its queue is drained) or was dropped (slave offline). Records no open remerge
     * needs any more are dropped.
     */
    public static void close(String slave) {
        List<VirtualFileSystemDirectory> directories;
        long oldest;
        synchronized (LOCK) {
            if (OPEN.remove(slave) == null) {
                return;
            }
            directories = new ArrayList<>(DIRECTORIES);
            oldest = oldestStartLocked();
            if (oldest == Long.MAX_VALUE) {
                DIRECTORIES.clear();
            }
        }
        // outside LOCK: LOCK and a directory's lock are never held together
        for (VirtualFileSystemDirectory directory : directories) {
            if (!directory.dropMovedAwayBefore(oldest)) {
                synchronized (LOCK) {
                    DIRECTORIES.remove(directory);
                }
            }
        }
    }

    /**
     * @return true if a remerge of the slave is open
     */
    public static boolean isOpen(String slave) {
        synchronized (LOCK) {
            return OPEN.containsKey(slave);
        }
    }

    /**
     * @return the start (master clock) of the oldest open remerge, {@link Long#MAX_VALUE} if none is open
     */
    static long oldestStart() {
        synchronized (LOCK) {
            return oldestStartLocked();
        }
    }

    private static long oldestStartLocked() {
        long oldest = Long.MAX_VALUE;
        for (long startedAt : OPEN.values()) {
            oldest = Math.min(oldest, startedAt);
        }
        return oldest;
    }

    /**
     * Registers a directory that is about to hold a moved-away record.
     *
     * @return false if no remerge is open: nothing must be recorded
     */
    static boolean track(VirtualFileSystemDirectory directory) {
        synchronized (LOCK) {
            if (OPEN.isEmpty()) {
                return false;
            }
            DIRECTORIES.add(directory);
            return true;
        }
    }

    /**
     * For tests: forgets every open remerge.
     */
    static void closeAll() {
        List<String> slaves;
        synchronized (LOCK) {
            slaves = new ArrayList<>(OPEN.keySet());
        }
        for (String slave : slaves) {
            close(slave);
        }
    }
}
