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
 * Outcome of one SRR build.
 */
public final class BuildResult {

    public enum Status {
        BUILT,
        SKIPPED_NUKED,
        SKIPPED_RAR5,
        NO_SFV,
        NO_RAR,
        /** A slave holding a needed file is offline: try again later. */
        RETRY,
        /** There is an SRR already, and an automatic build has nothing better: it stays as it is. */
        KEPT,
        FAILED
    }

    private final Status _status;
    private final String _message;
    private final byte[] _srr;
    private final int _samples;
    private final SrrDraft _draft;

    private BuildResult(Status status, String message, byte[] srr, int samples, SrrDraft draft) {
        _status = status;
        _message = message;
        _srr = srr;
        _samples = samples;
        _draft = draft;
    }

    public static BuildResult built(byte[] srr, String message) {
        return built(srr, message, 0, null);
    }

    static BuildResult built(byte[] srr, String message, int samples, SrrDraft draft) {
        return new BuildResult(Status.BUILT, message, srr, samples, draft);
    }

    public static BuildResult of(Status status, String message) {
        return new BuildResult(status, message, null, 0, null);
    }

    BuildResult withMessage(String message) {
        return new BuildResult(_status, message, _srr, _samples, _draft);
    }

    public Status getStatus() {
        return _status;
    }

    public String getMessage() {
        return _message;
    }

    /** @return the SRR file content, only for {@link Status#BUILT} */
    public byte[] getSrr() {
        return _srr;
    }

    /** @return the number of samples in the SRR */
    int getSamples() {
        return _samples;
    }

    /** @return what is needed to add the missing samples later, null when none is missing */
    SrrDraft getDraft() {
        return _draft;
    }

    @Override
    public String toString() {
        return _status + ": " + _message;
    }
}
