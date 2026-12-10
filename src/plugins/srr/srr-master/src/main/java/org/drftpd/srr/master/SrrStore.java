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
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Where SRR files are kept on the master, outside the VFS: {@code <srr.dir>/<section>/<release path>.srr}, the
 * release path being relative to the section base directory.
 */
public final class SrrStore {

    private SrrStore() {
    }

    /**
     * @param srrDir       srr.dir from the configuration
     * @param sectionName  section of the release ("default" is used when empty)
     * @param relativePath release path relative to the section base directory, "/" separated
     */
    public static Path target(Path srrDir, String sectionName, String relativePath) {
        String section = sectionName == null || sectionName.isBlank() ? "default" : sectionName;
        checkSegment(section);
        String rel = relativePath.startsWith("/") ? relativePath.substring(1) : relativePath;
        if (rel.isEmpty()) {
            throw new IllegalArgumentException("not a release directory: the section base directory itself");
        }
        Path p = srrDir.resolve(section);
        String[] segments = rel.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            checkSegment(segments[i]);
            p = p.resolve(i == segments.length - 1 ? segments[i] + ".srr" : segments[i]);
        }
        Path base = srrDir.toAbsolutePath().normalize();
        if (!p.toAbsolutePath().normalize().startsWith(base)) {
            throw new IllegalArgumentException("refused SRR path outside srr.dir: " + relativePath);
        }
        return p;
    }

    private static void checkSegment(String segment) {
        if (segment.isEmpty() || segment.equals(".") || segment.equals("..") || segment.indexOf('\\') >= 0
                || segment.indexOf(':') >= 0 || segment.indexOf('\0') >= 0 || segment.indexOf('/') >= 0) {
            throw new IllegalArgumentException("refused path segment: " + segment);
        }
    }

    /** Writes the file through a temporary file in the same directory, replacing an older SRR. */
    public static void write(Path target, byte[] srr) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), ".srr-", ".tmp");
        try {
            Files.write(tmp, srr);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
