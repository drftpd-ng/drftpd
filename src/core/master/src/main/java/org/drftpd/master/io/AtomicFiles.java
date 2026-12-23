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
package org.drftpd.master.io;

import java.io.File;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Crash-safe replacement of a file: the target is never deleted first, so at any moment it is
 * either the old or the new complete file.
 */
public final class AtomicFiles {

    /**
     * On Windows the move is tried again for about one second. The attempts are close together, to find the short
     * moment between two programs, or two reads of the same program, that have the file open.
     */
    static final int RETRIES = 50;
    private static final long RETRY_DELAY = 20;

    @FunctionalInterface
    interface Mover {
        void move(Path temp, Path target) throws IOException;
    }

    private AtomicFiles() {
    }

    /**
     * Moves temp over target. temp must be in the same directory as target and already be synced to disk.
     * On failure temp is left in place for the caller to clean up.
     * <p>
     * Windows refuses to replace a file while another program (virus scanner, backup, search index) has it open,
     * mostly for a few milliseconds: the move is tried again for about one second there.
     */
    public static void replace(Path temp, Path target) throws IOException {
        replace(temp, target, File.separatorChar == '\\', AtomicFiles::move);
    }

    static void replace(Path temp, Path target, boolean windows, Mover mover) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try {
                mover.move(temp, target);
                return;
            } catch (AccessDeniedException e) {
                // elsewhere an open file does not matter, and a directory in the way will not go away
                if (!windows || attempt == RETRIES || Files.isDirectory(target)) {
                    throw e;
                }
                try {
                    Thread.sleep(RETRY_DELAY);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private static void move(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
