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
     * @param crc   the checksum known to the master, 0 if not known yet
     * @param owner owner name, null if not known
     */
    record DirFile(String name, long size, boolean uploading, long crc, String owner) {
        DirFile(String name, long size, boolean uploading, long crc) {
            this(name, size, uploading, crc, null);
        }
    }

    /**
     * Whether SITE REQFILLED trusts the SFV of a directory, see {@link #sfvTrust}. The zipscript refuses a
     * second .sfv in a directory, so whoever uploads the first one decides what the release is; an SFV that
     * is not trusted is ignored, as if the directory had no .sfv.
     */
    enum SfvTrust {
        /**
         * its uploader also uploaded most of the release: the SFV is used
         */
        TRUSTED,
        /**
         * the owner of the .sfv file is not known (null, empty or the {@link #UNKNOWN_OWNER} placeholder)
         */
        UNKNOWN_OWNER,
        /**
         * none of the files it lists is there
         */
        NOTHING_PRESENT,
        /**
         * its uploader did not upload more than half of the bytes of the files it lists that are there, or
         * of the files of its directory
         */
        NOT_UPLOADER,
        /**
         * the .sfv file is not finished (see {@link SfvPendingException}) and its uploader did not upload more
         * than half of the bytes of the files of its directory
         */
        PENDING_NOT_UPLOADER
    }

    /**
     * Owner the VFS gives to files it did not see being uploaded (files found on a slave at remerge): it is
     * not a user, so it does not tell who uploaded the file.
     */
    static final String UNKNOWN_OWNER = "drftpd";

    /**
     * Files of an SFV: total is the number of entries, present the entries that are there, see
     * {@link #countSfv}; verified holds the names of those files; trust says whether the SFV is used at all.
     */
    record SfvCount(int present, int total, Set<String> verified, SfvTrust trust) {
        SfvCount(int present, int total, Set<String> verified) {
            this(present, total, verified, SfvTrust.TRUSTED);
        }

        boolean complete() {
            return present >= total;
        }
    }

    /**
     * An SFV that SITE REQFILLED ignored.
     *
     * @param dir    the directory of the SFV
     * @param reason why, never {@link SfvTrust#TRUSTED}
     */
    record IgnoredSfv(String dir, SfvTrust reason) {
    }

    /**
     * Thrown by {@link Dir#sfv()} when an .sfv file of the directory is still being uploaded, is empty or
     * was not completely transferred, unless {@link #ignorePendingSfv} ignores it.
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
     * @param ignored  the SFV files that were not trusted, in walk order: they were skipped as if their
     *                 directory had no .sfv (see {@link SfvTrust})
     */
    record Completeness(SfvState state, String dir, int present, int total, Set<String> verified, boolean sfvOnly,
                        Throwable cause, List<IgnoredSfv> ignored) {
        static final Completeness NO_SFV = new Completeness(SfvState.NO_SFV, null, 0, 0, Set.of(), false, null);

        Completeness(SfvState state, String dir, int present, int total, Set<String> verified, boolean sfvOnly,
                     Throwable cause) {
            this(state, dir, present, total, verified, sfvOnly, cause, List.of());
        }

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
         * @throws SfvPendingException if an .sfv file is not finished and {@link #ignorePendingSfv} does not ignore it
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
     * {@link #countSfv(Map, Collection)} plus {@link #sfvTrust}: what SITE REQFILLED uses.
     *
     * @param sfvOwner owner of the .sfv file, null if not known
     */
    static SfvCount countSfv(Map<String, Long> entries, Collection<DirFile> files, String sfvOwner) {
        SfvCount count = countSfv(entries, files);
        return new SfvCount(count.present(), count.total(), count.verified(), sfvTrust(entries, files, sfvOwner));
    }

    /**
     * Decides whether an SFV is trusted. The zipscript refuses a second .sfv in a directory and the request
     * directories are not sfv-first, so anyone can upload the .sfv of a request before the release; it is
     * only trusted when its uploader also uploaded most of the release:
     * <ul>
     * <li>the owner of the .sfv must be known: null, empty and {@link #UNKNOWN_OWNER} are not
     * (UNKNOWN_OWNER);</li>
     * <li>at least one file it lists must be there (NOTHING_PRESENT);</li>
     * <li>its owner must have uploaded more than half of the bytes of the files it lists that are there, and
     * more than half of the bytes of the files of the directory (NOT_UPLOADER), so that an .sfv listing only
     * its uploader's own file, or its own file and missing ones, does not decide the release of someone
     * else.</li>
     * </ul>
     * Files that count here are not empty, not being uploaded and not .sfv files; a listed file counts by its
     * name whatever its checksum, so that wrong checksums do not hide the files of others. Files with no known
     * owner count in the totals, never for the .sfv owner.
     *
     * @param entries  file name to CRC, as read from the SFV (with the name matching of the SFV)
     * @param files    the files of the directory of the SFV
     * @param sfvOwner owner of the .sfv file, null if not known
     */
    static SfvTrust sfvTrust(Map<String, Long> entries, Collection<DirFile> files, String sfvOwner) {
        if (sfvOwner == null || sfvOwner.isBlank() || UNKNOWN_OWNER.equals(sfvOwner)) {
            return SfvTrust.UNKNOWN_OWNER;
        }
        long listed = 0;
        long listedOwn = 0;
        long all = 0;
        long allOwn = 0;
        for (DirFile f : files) {
            if (f.size() <= 0 || f.uploading() || f.name().toLowerCase(Locale.ROOT).endsWith(".sfv")) {
                continue;
            }
            boolean own = sfvOwner.equals(f.owner());
            all = add(all, f.size());
            if (own) {
                allOwn = add(allOwn, f.size());
            }
            if (entries.containsKey(f.name())) {
                listed = add(listed, f.size());
                if (own) {
                    listedOwn = add(listedOwn, f.size());
                }
            }
        }
        if (listed == 0) {
            return SfvTrust.NOTHING_PRESENT;
        }
        if (!moreThanHalf(listedOwn, listed) || !moreThanHalf(allOwn, all)) {
            return SfvTrust.NOT_UPLOADER;
        }
        return SfvTrust.TRUSTED;
    }

    /**
     * Decides what to do with an .sfv file that is not finished (being uploaded, empty or without a transfer
     * time). It cannot be read yet, so the half of the rule of {@link #sfvTrust} that is about the files it
     * lists cannot apply; only its owner and the files of its directory decide, with the same ownership rule:
     * <ul>
     * <li>if no other file (not empty, not being uploaded, not .sfv) is there yet, nothing tells who the
     * release is from and the .sfv still blocks;</li>
     * <li>if its owner is not known (UNKNOWN_OWNER), or did not upload more than half of the bytes of those
     * files (PENDING_NOT_UPLOADER), it is ignored, as an SFV that is not trusted;</li>
     * <li>otherwise its owner is the main uploader and it blocks, as it always did.</li>
     * </ul>
     *
     * @param files    the files of the directory of the .sfv file
     * @param sfvOwner owner of the .sfv file, null if not known
     * @return the SFV to ignore (it lists nothing and is never {@link SfvTrust#TRUSTED})
     * @throws SfvPendingException if the .sfv file blocks
     */
    static SfvCount ignorePendingSfv(Collection<DirFile> files, String sfvOwner, String sfvPath)
            throws SfvPendingException {
        long all = 0;
        long allOwn = 0;
        for (DirFile f : files) {
            if (f.size() <= 0 || f.uploading() || f.name().toLowerCase(Locale.ROOT).endsWith(".sfv")) {
                continue;
            }
            all = add(all, f.size());
            if (sfvOwner != null && sfvOwner.equals(f.owner())) {
                allOwn = add(allOwn, f.size());
            }
        }
        if (all == 0) {
            throw new SfvPendingException(sfvPath);
        }
        if (sfvOwner == null || sfvOwner.isBlank() || UNKNOWN_OWNER.equals(sfvOwner)) {
            return new SfvCount(0, 0, Set.of(), SfvTrust.UNKNOWN_OWNER);
        }
        if (!moreThanHalf(allOwn, all)) {
            return new SfvCount(0, 0, Set.of(), SfvTrust.PENDING_NOT_UPLOADER);
        }
        throw new SfvPendingException(sfvPath);
    }

    /**
     * An .sfv file that is not finished: its path and its owner (null if not known).
     */
    record PendingSfv(String path, String owner) {
    }

    /**
     * Decides on every .sfv file of a directory that is not finished, with {@link #ignorePendingSfv}: the
     * directory blocks if any of them blocks, whatever their order in the listing. More than one can be there,
     * since the zipscript refuses a second .sfv only once the first one is finished and readable.
     *
     * @param files   the files of the directory
     * @param pending the .sfv files of the directory that are not finished, at least one
     * @return the SFV to ignore, the first one's (they list nothing and are never {@link SfvTrust#TRUSTED})
     * @throws SfvPendingException for the first .sfv file that blocks
     */
    static SfvCount ignorePendingSfvs(Collection<DirFile> files, List<PendingSfv> pending)
            throws SfvPendingException {
        SfvCount ignored = null;
        for (PendingSfv p : pending) {
            SfvCount c = ignorePendingSfv(files, p.owner(), p.path());
            if (ignored == null) {
                ignored = c;
            }
        }
        return ignored;
    }

    private static boolean moreThanHalf(long part, long whole) {
        return part > whole - part;
    }

    /**
     * Walks dir and all its sub directories. An SFV that is not {@link SfvTrust#TRUSTED} is skipped, as if
     * its directory had no .sfv, and listed in {@link Completeness#ignored()}. The first directory that is
     * incomplete, pending or cannot be read gives the state (in that walk order); otherwise COMPLETE if at
     * least one trusted SFV was found, NO_SFV if none. A RuntimeException gives UNKNOWN. A {@link LinkageError} (zipscript plugin missing) is not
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
                    w.unreadable == 0, null, List.copyOf(w.ignored));
        }
        if (!w.found) {
            return w.ignored.isEmpty() ? Completeness.NO_SFV : new Completeness(SfvState.NO_SFV, null, 0, 0,
                    Set.of(), false, null, List.copyOf(w.ignored));
        }
        return new Completeness(SfvState.COMPLETE, null, 0, 0, Set.copyOf(w.verified), true, null,
                List.copyOf(w.ignored));
    }

    private static final class Walk {
        boolean found;
        int unreadable;
        SfvState problem;
        String problemDir;
        int present;
        int total;
        final Set<String> verified = new HashSet<>();
        final List<IgnoredSfv> ignored = new ArrayList<>();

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
                if (count != null && count.trust() != SfvTrust.TRUSTED) {
                    ignored.add(new IgnoredSfv(dir.path(), count.trust()));
                } else if (count != null) {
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
     * <li>every trusted SFV in it must be complete (INCOMPLETE, SFV_PENDING, SFV_ERROR; skipped with override,
     * when there is no trusted SFV or when the zipscript is not available); an SFV that is not trusted
     * ({@link #sfvTrust}) is ignored, as if its directory had no .sfv;</li>
     * <li>when every trusted SFV could be read, only the files listed in one with a matching CRC count, otherwise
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
