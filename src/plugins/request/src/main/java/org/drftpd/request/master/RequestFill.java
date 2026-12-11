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
         * The users who uploaded at least reqfilled.minsize of the release, 4.0.13 and later.
         */
        UPLOADERS,
        /**
         * The user who runs SITE REQFILLED, as in 4.0.12 (who must have uploaded into the directory).
         */
        RUNNER
    }

    enum Status {
        ALLOWED, EMPTY, INCOMPLETE, SFV_PENDING, SFV_ERROR, TOO_SMALL, NO_UPLOADER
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
         * an .sfv file is still being uploaded, is empty or has no transfer time yet
         */
        PENDING,
        /**
         * an SFV could not be read (slave offline...), see {@link Completeness#dir()}
         */
        ERROR,
        /**
         * the zipscript plugin is not available or failed, SFV files cannot be checked
         */
        UNKNOWN
    }

    /**
     * A file of the request directory (or a sub directory) that is finished.
     *
     * @param path  full VFS path
     * @param owner owner name, may be null
     */
    record CountedFile(String path, String owner, long size) {
    }

    /**
     * A file of a directory, as seen when comparing it with the SFV of that directory.
     *
     * @param crc the checksum known to the master, 0 if not known yet
     */
    record DirFile(String name, long size, boolean uploading, long crc) {
    }

    /**
     * Files of an SFV: total is the number of entries, present the entries that are there, see
     * {@link #countSfv}; verified holds the names of those files.
     */
    record SfvCount(int present, int total, Set<String> verified) {
        boolean complete() {
            return present >= total;
        }
    }

    /**
     * Thrown by {@link Dir#sfv()} when an .sfv file of the directory is still being uploaded, is empty or
     * was not completely transferred.
     */
    static final class SfvPendingException extends Exception {
        SfvPendingException(String sfv) {
            super(sfv);
        }
    }

    /**
     * @param state    see {@link SfvState}
     * @param dir      the first directory that is incomplete, pending or could not be checked, null otherwise
     * @param present  files of the SFV of dir that are there, for INCOMPLETE
     * @param total    files listed in the SFV of dir, for INCOMPLETE
     * @param verified full paths of the files listed in an SFV that are there; only files in this set count
     *                 when {@link #sfvOnly()}
     * @param sfvOnly  true when SFV files were found and all of them could be read (COMPLETE or INCOMPLETE)
     * @param cause    for UNKNOWN, what went wrong
     */
    record Completeness(SfvState state, String dir, int present, int total, Set<String> verified, boolean sfvOnly,
                        Throwable cause) {
        static final Completeness NO_SFV = new Completeness(SfvState.NO_SFV, null, 0, 0, Set.of(), false, null);

        static Completeness unknown(Throwable cause) {
            return new Completeness(SfvState.UNKNOWN, null, 0, 0, Set.of(), false, cause);
        }
    }

    /**
     * A directory of a request.
     */
    interface Dir {
        /**
         * @return the files of the SFV of this directory, null if it has no .sfv file
         * @throws SfvPendingException if an .sfv file is not finished
         * @throws RuntimeException    if the zipscript plugin failed, the SFV is then treated as unknown
         * @throws Exception           if the SFV cannot be read now (slave offline...)
         */
        SfvCount sfv() throws Exception;

        /**
         * @return the sub directories
         */
        Collection<? extends Dir> children() throws FileNotFoundException;

        String path();
    }

    /**
     * Compares the entries of an SFV with the files of its directory. An entry is present when a file of
     * that name (as matched by entries) is not empty, not being uploaded, and its checksum is known and
     * matches the SFV. A checksum of 0 means not verified yet: the entry is missing.
     *
     * @param entries file name to CRC, as read from the SFV
     */
    static SfvCount countSfv(Map<String, Long> entries, Collection<DirFile> files) {
        Set<String> verified = new LinkedHashSet<>();
        for (DirFile f : files) {
            Long crc = entries.get(f.name());
            if (crc == null || f.size() <= 0 || f.uploading() || f.crc() == 0L || f.crc() != crc) {
                continue;
            }
            verified.add(f.name());
        }
        return new SfvCount(verified.size(), entries.size(), verified);
    }

    /**
     * Walks dir and all its sub directories. The first directory that is incomplete, pending or cannot be
     * read gives the state (in that walk order); otherwise COMPLETE if at least one SFV was found, NO_SFV if
     * none. A RuntimeException gives UNKNOWN. A {@link LinkageError} (zipscript plugin missing) is not
     * caught here.
     */
    static Completeness completeness(Dir root) {
        Walk w = new Walk();
        try {
            w.visit(root);
        } catch (RuntimeException e) {
            return Completeness.unknown(e);
        }
        if (w.problem != null) {
            return new Completeness(w.problem, w.problemDir, w.present, w.total, Set.copyOf(w.verified),
                    w.unreadable == 0, null);
        }
        if (!w.found) {
            return Completeness.NO_SFV;
        }
        return new Completeness(SfvState.COMPLETE, null, 0, 0, Set.copyOf(w.verified), true, null);
    }

    private static final class Walk {
        boolean found;
        int unreadable;
        SfvState problem;
        String problemDir;
        int present;
        int total;
        final Set<String> verified = new HashSet<>();

        void problem(SfvState state, String dir, int present, int total) {
            if (problem == null) {
                problem = state;
                problemDir = dir;
                this.present = present;
                this.total = total;
            }
        }

        void visit(Dir dir) {
            try {
                SfvCount count = dir.sfv();
                if (count != null) {
                    found = true;
                    for (String name : count.verified()) {
                        verified.add(join(dir.path(), name));
                    }
                    if (!count.complete()) {
                        problem(SfvState.INCOMPLETE, dir.path(), count.present(), count.total());
                    }
                }
            } catch (SfvPendingException e) {
                found = true;
                unreadable++;
                problem(SfvState.PENDING, dir.path(), 0, 0);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                found = true;
                unreadable++;
                problem(SfvState.ERROR, dir.path(), 0, 0);
            }
            Collection<? extends Dir> children;
            try {
                children = dir.children();
            } catch (FileNotFoundException e) {
                unreadable++;
                problem(SfvState.ERROR, dir.path(), 0, 0);
                return;
            }
            for (Dir child : children) {
                visit(child);
            }
        }
    }

    static String join(String dir, String name) {
        return dir.endsWith("/") ? dir + name : dir + "/" + name;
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
            return Completeness.unknown(e);
        }
    }

    /**
     * @param status       ALLOWED if the request is filled
     * @param completeness the SFV check, NO_SFV if it was not done
     * @param credited     for ALLOWED, the users who get +1 REQUESTSFILLED
     * @param total        size of the files that count
     */
    record Decision(Status status, Completeness completeness, List<String> credited, long total) {
    }

    /**
     * Decides whether a request directory is filled, whoever runs the command, and who gets the credit:
     * <ol>
     * <li>it must hold a non-empty finished file (EMPTY);</li>
     * <li>every SFV in it must be complete (INCOMPLETE, SFV_PENDING, SFV_ERROR; skipped with override, when
     * there is no SFV or when the zipscript is not available);</li>
     * <li>when every SFV could be read, only the files listed in an SFV with a matching CRC count, otherwise
     * all the files; the files that count must add up to minSize (TOO_SMALL);</li>
     * <li>an uploader is credited when the files of theirs that count add up to minSize and they are still
     * a user; without such an uploader the fill is refused (NO_UPLOADER), unless override, then nobody is
     * credited.</li>
     * </ol>
     *
     * @param files        the finished files of the request directory (recursively)
     * @param completeness only asked for when the directory is not empty
     * @param override     the runner matches request.fill.override
     * @param isUser       true for a name that is an existing (not deleted) user
     */
    static Decision decide(Collection<CountedFile> files, Supplier<Completeness> completeness, long minSize,
                           boolean override, Predicate<String> isUser) {
        boolean any = false;
        for (CountedFile f : files) {
            if (f.owner() != null && f.size() > 0) {
                any = true;
                break;
            }
        }
        if (!any) {
            return new Decision(Status.EMPTY, Completeness.NO_SFV, List.of(), 0);
        }
        Completeness c = completeness.get();
        if (!override) {
            switch (c.state()) {
                case INCOMPLETE:
                    return new Decision(Status.INCOMPLETE, c, List.of(), 0);
                case PENDING:
                    return new Decision(Status.SFV_PENDING, c, List.of(), 0);
                case ERROR:
                    return new Decision(Status.SFV_ERROR, c, List.of(), 0);
                default:
                    break;
            }
        }
        long total = 0;
        Map<String, Long> shares = new LinkedHashMap<>();
        for (CountedFile f : files) {
            if (f.size() <= 0 || (c.sfvOnly() && !c.verified().contains(f.path()))) {
                continue;
            }
            total = add(total, f.size());
            if (f.owner() != null) {
                shares.merge(f.owner(), f.size(), RequestFill::add);
            }
        }
        if (total < minSize) {
            return new Decision(Status.TOO_SMALL, c, List.of(), total);
        }
        List<String> credited = new ArrayList<>();
        for (Map.Entry<String, Long> share : shares.entrySet()) {
            if (share.getValue() >= minSize && isUser.test(share.getKey())) {
                credited.add(share.getKey());
            }
        }
        if (credited.isEmpty() && !override) {
            return new Decision(Status.NO_UPLOADER, c, List.of(), total);
        }
        return new Decision(Status.ALLOWED, c, List.copyOf(credited), total);
    }

    private static long add(long a, long b) {
        // saturate instead of overflowing
        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }
}
