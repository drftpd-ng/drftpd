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
package org.drftpd.request.master;

import java.io.FileNotFoundException;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Rules of SITE REQFILLED when the fill is credited to the uploaders (reqfilled.credit=uploaders).
 * <p>
 * Nothing here touches the VFS, the user manager or the zipscript plugin, so it can be tested on its own.
 * The zipscript backed {@link Dir} is {@link ZipscriptSfvDir}.
 */
final class RequestFill {

    private RequestFill() {
    }

    /**
     * Who gets REQUESTSFILLED when a request is filled (reqfilled.credit).
     */
    enum CreditMode {
        /**
         * Every user who owns a file that counts in the request directory, 4.0.13 and later.
         */
        UPLOADERS,
        /**
         * The user who runs SITE REQFILLED, as in 4.0.12 (who must have uploaded into the directory).
         */
        RUNNER
    }

    enum Status {
        ALLOWED, EMPTY, INCOMPLETE, SFV_ERROR, TOO_SMALL
    }

    enum SfvState {
        /**
         * no SFV in the request directory or its sub directories
         */
        NO_SFV,
        /**
         * every SFV found is complete
         */
        COMPLETE,
        /**
         * an SFV is not complete, see {@link Completeness#dir()}
         */
        INCOMPLETE,
        /**
         * an SFV could not be read (slave offline...), see {@link Completeness#dir()}
         */
        ERROR,
        /**
         * the zipscript plugin is not available, SFV files cannot be checked
         */
        UNKNOWN
    }

    /**
     * @param state   see {@link SfvState}
     * @param dir     the directory that is incomplete or could not be checked, null otherwise
     * @param present files of the SFV of dir that are there, for INCOMPLETE
     * @param total   files listed in the SFV of dir, for INCOMPLETE
     */
    record Completeness(SfvState state, String dir, int present, int total) {
        static final Completeness NO_SFV = new Completeness(SfvState.NO_SFV, null, 0, 0);
        static final Completeness COMPLETE = new Completeness(SfvState.COMPLETE, null, 0, 0);
        static final Completeness UNKNOWN = new Completeness(SfvState.UNKNOWN, null, 0, 0);
    }

    /**
     * Files of an SFV: total is the number of entries, present the entries that are there,
     * not empty, not being uploaded and have the checksum of the SFV.
     */
    record SfvCount(int present, int total) {
        boolean complete() {
            return present >= total;
        }
    }

    /**
     * A directory of a request.
     */
    interface Dir {
        /**
         * @return the files of the SFV of this directory, null if it has no SFV
         * @throws Exception if the SFV cannot be read
         */
        SfvCount sfv() throws Exception;

        /**
         * @return the sub directories
         */
        Collection<? extends Dir> children() throws FileNotFoundException;

        String path();
    }

    /**
     * Walks dir and its sub directories. The first SFV that is not complete or cannot be read decides;
     * otherwise COMPLETE if at least one SFV was found, NO_SFV if none. A {@link LinkageError} (zipscript
     * plugin missing) is not caught here.
     */
    static Completeness completeness(Dir dir) {
        boolean[] found = new boolean[1];
        Completeness result = walk(dir, found);
        if (result != null) {
            return result;
        }
        return found[0] ? Completeness.COMPLETE : Completeness.NO_SFV;
    }

    private static Completeness walk(Dir dir, boolean[] found) {
        try {
            SfvCount count = dir.sfv();
            if (count != null) {
                found[0] = true;
                if (!count.complete()) {
                    return new Completeness(SfvState.INCOMPLETE, dir.path(), count.present(), count.total());
                }
            }
            for (Dir child : dir.children()) {
                Completeness c = walk(child, found);
                if (c != null) {
                    return c;
                }
            }
            return null;
        } catch (Exception e) {
            return new Completeness(SfvState.ERROR, dir.path(), 0, 0);
        }
    }

    /**
     * @param dir gives the directory to check; creating it may need the zipscript plugin
     * @return {@link #completeness} of the directory, or UNKNOWN if the zipscript plugin is not available
     * ({@link LinkageError})
     */
    static Completeness completenessOrUnknown(Supplier<? extends Dir> dir) {
        try {
            return completeness(dir.get());
        } catch (LinkageError e) {
            return Completeness.UNKNOWN;
        }
    }

    /**
     * Decides whether a request directory is filled, whoever runs the command: it must hold a non-empty
     * file (EMPTY), every SFV in it must be complete (INCOMPLETE, SFV_ERROR; skipped when there is no SFV
     * or the zipscript is not available) and the files must add up to at least minSize bytes (TOO_SMALL).
     *
     * @param files        (owner, size) of the files that count, see {@link Request#countedFiles}
     * @param completeness only asked for when the directory is not empty
     */
    static Status check(Collection<Map.Entry<String, Long>> files, Supplier<Completeness> completeness, long minSize) {
        if (Request.nonEmptyFileOwners(files).isEmpty()) {
            return Status.EMPTY;
        }
        Completeness c = completeness.get();
        if (c.state() == SfvState.INCOMPLETE) {
            return Status.INCOMPLETE;
        }
        if (c.state() == SfvState.ERROR) {
            return Status.SFV_ERROR;
        }
        return totalSize(files) < minSize ? Status.TOO_SMALL : Status.ALLOWED;
    }

    /**
     * @return the size of the non-empty files, saturated at Long.MAX_VALUE
     */
    static long totalSize(Collection<Map.Entry<String, Long>> files) {
        long total = 0;
        for (Map.Entry<String, Long> f : files) {
            if (f.getValue() != null && f.getValue() > 0) {
                total = total > Long.MAX_VALUE - f.getValue() ? Long.MAX_VALUE : total + f.getValue();
            }
        }
        return total;
    }

    /**
     * @param files  (owner, size) of the files that count
     * @param isUser true for a name that is an existing (not deleted) user
     * @return every distinct owner of a non-empty file, in the order found, without the owners that are
     * not users (deleted users, "nobody")
     */
    static List<String> uploaders(Collection<Map.Entry<String, Long>> files, Predicate<String> isUser) {
        Set<String> owners = new LinkedHashSet<>(Request.nonEmptyFileOwners(files));
        List<String> users = new ArrayList<>();
        for (String owner : owners) {
            if (isUser.test(owner)) {
                users.add(owner);
            }
        }
        return users;
    }

    /**
     * @return the users who get +1 REQUESTSFILLED: the runner in RUNNER mode, otherwise the uploaders
     */
    static List<String> credited(CreditMode mode, String runner, Collection<Map.Entry<String, Long>> files,
                                 Predicate<String> isUser) {
        if (mode == CreditMode.RUNNER) {
            return List.of(runner);
        }
        return uploaders(files, isUser);
    }
}
