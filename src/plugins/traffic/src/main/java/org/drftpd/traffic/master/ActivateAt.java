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
package org.drftpd.traffic.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Logic of the optional x.activateat key: a rule only acts on a slow transfer once at least that percent
 * of the release is complete. Free of any VFS or zipscript dependency so it can be unit tested; the zipscript
 * backed lookup is in {@link SfvCompleteness} and is only touched when the key is set.
 */
public final class ActivateAt {
    private static final Logger logger = LogManager.getLogger(ActivateAt.class);

    /** Value meaning "not configured": the rule always acts. */
    public static final int OFF = 0;

    private ActivateAt() {
    }

    /**
     * @param raw       the raw property value, null if the key is absent
     * @param key       full key name, used in the warning (e.g. "3.activateat")
     * @param entryName name of the traffic entry, used in the warning
     * @return the percent (1..100), or {@link #OFF} if the key is missing, blank or invalid
     */
    public static int parse(String raw, String key, String entryName) {
        if (raw == null || raw.isBlank()) {
            return OFF;
        }
        try {
            int value = Integer.parseInt(raw.trim());
            if (value >= 1 && value <= 100) {
                return value;
            }
        } catch (NumberFormatException e) {
            // handled below
        }
        logger.warn("Invalid {}='{}' for traffic entry '{}': expected a whole number from 1 to 100, ignoring the key",
                key, raw.trim(), entryName);
        return OFF;
    }

    /**
     * @param activateAt percent from {@link #parse}, {@link #OFF} always acts
     * @param lookup     returns {present, total} files of the release SFV, or null when there is no SFV or
     *                   it cannot be determined. Only called when activateAt is set.
     * @return true if the rule must act: not configured, completeness unknown, or at least activateAt percent complete
     */
    public static boolean shouldAct(int activateAt, Supplier<int[]> lookup) {
        if (activateAt <= OFF) {
            return true;
        }
        int[] status;
        try {
            status = lookup.get();
        } catch (RuntimeException | LinkageError e) {
            logger.debug("Release completeness unknown, acting as usual", e);
            return true;
        }
        if (status == null || status.length != 2 || status[1] <= 0) {
            return true;
        }
        return (long) status[0] * 100 >= (long) activateAt * status[1];
    }

    /** A file of the release directory, reduced to what the counting needs. */
    public static final class FileInfo {
        private final String _name;
        private final long _size;
        private final boolean _uploading;

        public FileInfo(String name, long size, boolean uploading) {
            _name = name;
            _size = size;
            _uploading = uploading;
        }
    }

    /**
     * Counts the SFV entries that are present: a file with that name (case insensitive) that is not empty
     * and not being uploaded. Files that are only offline still count as present.
     *
     * @return {present, total} where total is the number of distinct SFV entries
     */
    public static int[] countPresent(Collection<String> sfvEntries, Collection<FileInfo> files) {
        return countPresent(sfvEntries, files, null);
    }

    /**
     * Same as {@link #countPresent(Collection, Collection)}, but the file named transferred (case insensitive)
     * never counts as present. The slow transfer event is published after the transfer was stopped, when that
     * file is no longer marked as being uploaded, yet it is by definition not complete.
     */
    public static int[] countPresent(Collection<String> sfvEntries, Collection<FileInfo> files, String transferred) {
        String skip = transferred == null ? null : transferred.toLowerCase(Locale.ROOT);
        Set<String> wanted = new HashSet<>();
        for (String entry : sfvEntries) {
            wanted.add(entry.toLowerCase(Locale.ROOT));
        }
        Set<String> found = new HashSet<>();
        for (FileInfo file : files) {
            String name = file._name.toLowerCase(Locale.ROOT);
            if (file._size > 0 && !file._uploading && !name.equals(skip) && wanted.contains(name)) {
                found.add(name);
            }
        }
        return new int[]{found.size(), wanted.size()};
    }
}
