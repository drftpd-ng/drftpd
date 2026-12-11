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
package org.drftpd.traffic.master;

import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.zipscript.common.sfv.SFVInfo;
import org.drftpd.zipscript.master.sfv.vfs.ZipscriptVFSDataSFV;

import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.List;

/**
 * Completeness of a release from the zipscript SFV data. This is the only class of the traffic plugin that
 * needs the zipscript plugin and it is only loaded when x.activateat is used; if zipscript is not available
 * the resulting LinkageError is treated as "unknown" by {@link ActivateAt#shouldAct}.
 */
final class SfvCompleteness {
    private SfvCompleteness() {
    }

    /**
     * zipscript's own SFVStatus counts a file as soon as its checksum matches, even while it is still being
     * uploaded, so the files are counted here (see {@link ActivateAt#countPresent}).
     *
     * @param transferred name of the file of the slow transfer, never counted as present (may be null)
     * @return {present, total} files of the SFV in dir, or null if dir has no SFV or it cannot be read
     */
    static int[] lookup(DirectoryHandle dir, String transferred) {
        try {
            SFVInfo info = new ZipscriptVFSDataSFV(dir).getSFVInfo();
            List<ActivateAt.FileInfo> files = new ArrayList<>();
            for (FileHandle file : dir.getFilesUnchecked()) {
                try {
                    if (file.isFile()) {
                        files.add(new ActivateAt.FileInfo(file.getName(), file.getSize(), file.isUploading()));
                    }
                } catch (FileNotFoundException e) {
                    // vanished meanwhile, does not count
                }
            }
            return ActivateAt.countPresent(info.getEntries().keySet(), files, transferred);
        } catch (Exception e) {
            // no .sfv in this directory, or it cannot be read
            return null;
        }
    }
}
