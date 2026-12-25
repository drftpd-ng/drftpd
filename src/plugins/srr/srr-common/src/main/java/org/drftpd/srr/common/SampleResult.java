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
package org.drftpd.srr.common;

import java.io.Serial;
import java.io.Serializable;

/**
 * What a slave made of one sample file: the content of an SRS file, or the reason why there is none.
 */
public final class SampleResult implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L;

    public enum Status {
        OK,
        /** Not a container we support, or a broken, crafted or too large one: asking again gives the same answer. */
        NO_DATA,
        /** The slave is still reading another sample, or this one changed while it was read: ask again later. */
        BUSY
    }

    private final Status _status;
    private final String _reason;
    private final byte[] _srs;

    private SampleResult(Status status, String reason, byte[] srs) {
        _status = status;
        _reason = reason;
        _srs = srs;
    }

    public static SampleResult ok(byte[] srs) {
        return new SampleResult(Status.OK, "", srs);
    }

    public static SampleResult noData(String reason) {
        return new SampleResult(Status.NO_DATA, reason, null);
    }

    public static SampleResult busy(String reason) {
        return new SampleResult(Status.BUSY, reason, null);
    }

    public Status getStatus() {
        return _status;
    }

    public String getReason() {
        return _reason;
    }

    /** @return the SRS file content, only for {@link Status#OK} */
    public byte[] getSrs() {
        return _srs;
    }
}
