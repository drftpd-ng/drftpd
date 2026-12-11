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
package org.drftpd.srr.slave;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;

/**
 * Maps a VFS path sent by the master to a regular file below one of the slave roots, refusing anything that could
 * leave the roots: "." or ".." segments, backslashes, NUL, ':' on Windows, and symbolic links that point outside.
 */
public final class SlavePathResolver {

    /** On Windows ':' names a drive or an alternate data stream; elsewhere it is an ordinary character. */
    static final boolean WINDOWS = File.separatorChar == '\\';

    private SlavePathResolver() {
    }

    /**
     * @param roots   slave roots, in the order they are searched
     * @param vfsPath absolute VFS path ("/section/release/file.rar")
     * @return the real path of the first existing regular file below a root
     * @throws FileNotFoundException if the path is refused or no root holds a regular file for it
     */
    public static Path resolve(List<Path> roots, String vfsPath) throws IOException {
        String relative = checkVfsPath(vfsPath);
        for (Path root : roots) {
            Path realRoot;
            try {
                realRoot = root.toRealPath();
            } catch (IOException e) {
                continue;
            }
            Path candidate;
            try {
                candidate = realRoot.resolve(relative).normalize();
            } catch (InvalidPathException e) {
                throw new FileNotFoundException("Refused path: " + vfsPath);
            }
            if (!candidate.startsWith(realRoot) || !Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            Path real = candidate.toRealPath();
            if (!real.startsWith(realRoot)) {
                throw new FileNotFoundException("Refused path outside the slave roots: " + vfsPath);
            }
            if (!Files.isRegularFile(real)) {
                continue;
            }
            return real;
        }
        throw new FileNotFoundException(vfsPath + " wasn't found in any root");
    }

    /** @return the path without its leading "/", after checking every segment */
    static String checkVfsPath(String vfsPath) throws FileNotFoundException {
        if (vfsPath == null || !vfsPath.startsWith("/") || vfsPath.length() < 2) {
            throw new FileNotFoundException("Refused path: " + vfsPath);
        }
        if (vfsPath.indexOf('\\') >= 0 || vfsPath.indexOf('\0') >= 0 || (WINDOWS && vfsPath.indexOf(':') >= 0)) {
            throw new FileNotFoundException("Refused path: " + vfsPath);
        }
        String relative = vfsPath.substring(1);
        for (String segment : relative.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw new FileNotFoundException("Refused path: " + vfsPath);
            }
        }
        return relative;
    }
}
