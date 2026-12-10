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

import java.io.Serializable;

/**
 * Result of walking one RAR volume: the bytes that follow the SRR RAR File Block for this volume in an SRR file
 * (every RAR header block, with packed file data and recovery record data left out, plus an optional SRR padding
 * block), or the reason why the volume cannot be used.
 */
public class RarVolumeHeaders implements Serializable {
    private static final long serialVersionUID = 1L;

    public enum Status {
        /** RAR 1.5 - 4.x volume, {@link #getBlocks()} is set. */
        OK,
        /** RAR 5.0 signature: not supported by the SRR format description used here. */
        RAR5,
        /** No RAR signature at the start of the file. */
        NOT_RAR
    }

    private final Status _status;
    private final String _name;
    private final long _size;
    private final byte[] _blocks;
    private final boolean _recoveryRemoved;

    public RarVolumeHeaders(Status status, String name, long size, byte[] blocks, boolean recoveryRemoved) {
        _status = status;
        _name = name;
        _size = size;
        _blocks = blocks;
        _recoveryRemoved = recoveryRemoved;
    }

    public static RarVolumeHeaders unsupported(Status status, String name, long size) {
        return new RarVolumeHeaders(status, name, size, new byte[0], false);
    }

    public Status getStatus() {
        return _status;
    }

    public String getName() {
        return _name;
    }

    public long getSize() {
        return _size;
    }

    /** SRR bytes for this volume, empty unless {@link #getStatus()} is {@link Status#OK}. */
    public byte[] getBlocks() {
        return _blocks;
    }

    /** True when recovery record data was found and left out. */
    public boolean isRecoveryRemoved() {
        return _recoveryRemoved;
    }
}
