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
        FAILED
    }

    private final Status _status;
    private final String _message;
    private final byte[] _srr;

    private BuildResult(Status status, String message, byte[] srr) {
        _status = status;
        _message = message;
        _srr = srr;
    }

    public static BuildResult built(byte[] srr, String message) {
        return new BuildResult(Status.BUILT, message, srr);
    }

    public static BuildResult of(Status status, String message) {
        return new BuildResult(status, message, null);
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

    @Override
    public String toString() {
        return _status + ": " + _message;
    }
}
