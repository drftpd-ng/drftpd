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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32;

/**
 * The SRR file of one release over the tries of an automatic build. It is written as soon as all volumes are read, also
 * when samples are missing. Later tries only replace it, and only with one that has more samples: whatever goes wrong
 * then, the file stays.
 */
final class SrrFile {

    private static final String TAKEN = "it was written by somebody else meanwhile";

    private final Path _target;
    private final boolean _overwrite;
    private boolean _written;
    private long _size;
    private long _crc;
    private int _samples;
    private SrrDraft _draft;

    /** @param overwrite true to replace a file that is already there (SITE SRR), false to leave it alone */
    SrrFile(Path target, boolean overwrite) {
        _target = target;
        _overwrite = overwrite;
    }

    /** @return about how much memory is kept for a later try */
    long draftBytes() {
        return _draft == null ? 0 : _draft.bytes();
    }

    /** Frees the memory a later try would save slave reads with: it then reads everything again. */
    void forgetDraft() {
        _draft = null;
    }

    /**
     * @param last no try comes after this one: write what there is
     * @return RETRY or a BUILT result with a draft when another try makes sense
     */
    BuildResult attempt(SrrBuilder builder, ReleaseSource source, boolean last) {
        if (!_written) {
            if (isTaken()) {
                return kept(TAKEN);
            }
            BuildResult result = builder.build(source);
            if (result.getStatus() != BuildResult.Status.BUILT) {
                return result;
            }
            if (isTaken()) {
                return kept(TAKEN);
            }
            try {
                return write(result);
            } catch (IOException e) {
                return BuildResult.of(BuildResult.Status.FAILED, "cannot write " + _target + ": " + e.getMessage());
            }
        }
        if (!isAsWritten()) {
            return kept("it was replaced or removed meanwhile");
        }
        BuildResult result = builder.build(source, _draft);
        if (result.getStatus() == BuildResult.Status.RETRY) {
            return last ? kept(result.getMessage()) : result;
        }
        if (result.getStatus() != BuildResult.Status.BUILT) {
            return kept(result.getMessage());
        }
        _draft = result.getDraft();
        if (_draft != null && !last) {
            return BuildResult.of(BuildResult.Status.RETRY, result.getMessage());
        }
        if (result.getSamples() <= _samples) {
            return kept(result.getMessage());
        }
        try {
            return write(result);
        } catch (IOException e) {
            return kept("cannot replace it: " + e.getMessage());
        }
    }

    private BuildResult write(BuildResult result) throws IOException {
        SrrStore.write(_target, result.getSrr());
        _written = true;
        _size = result.getSrr().length;
        _crc = crc(result.getSrr());
        _samples = result.getSamples();
        _draft = result.getDraft();
        return result.withMessage(result.getMessage() + ", written to " + _target);
    }

    private BuildResult kept(String reason) {
        return BuildResult.of(BuildResult.Status.KEPT, _target + " stays as it is: " + reason);
    }

    /** SITE SRR or an admin may have written the file since the build was planned. */
    private boolean isTaken() {
        return !_overwrite && Files.exists(_target);
    }

    /** SITE SRR or an admin may have changed the file between two tries. */
    private boolean isAsWritten() {
        try {
            return Files.size(_target) == _size && crc(Files.readAllBytes(_target)) == _crc;
        } catch (IOException e) {
            return false;
        }
    }

    private static long crc(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return crc.getValue();
    }
}
