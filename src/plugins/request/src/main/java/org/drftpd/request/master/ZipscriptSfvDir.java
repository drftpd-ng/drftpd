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

import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.zipscript.common.sfv.SFVInfo;
import org.drftpd.zipscript.master.sfv.vfs.ZipscriptVFSDataSFV;

import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;

/**
 * {@link RequestFill.Dir} backed by the zipscript SFV data of a directory. This is the only class of the
 * request plugin that uses the zipscript plugin; if that plugin is not installed, using this class throws a
 * {@link LinkageError} and SITE REQFILLED falls back to the size check.
 */
final class ZipscriptSfvDir implements RequestFill.Dir {

    private final DirectoryHandle _dir;

    ZipscriptSfvDir(DirectoryHandle dir) {
        _dir = dir;
    }

    @Override
    public RequestFill.SfvCount sfv() throws Exception {
        SFVInfo info;
        try {
            info = new ZipscriptVFSDataSFV(_dir).getSFVInfo();
        } catch (FileNotFoundException e) {
            // no .sfv in this directory
            return null;
        }
        Map<String, Long> entries = info.getEntries();
        int present = 0;
        for (FileHandle file : _dir.getFilesUnchecked()) {
            try {
                if (!file.isFile() || !entries.containsKey(file.getName())
                        || file.isUploading() || file.getSize() <= 0) {
                    continue;
                }
                if (file.getCheckSum() == entries.get(file.getName())) {
                    present++;
                }
            } catch (FileNotFoundException | NoAvailableSlaveException e) {
                // vanished meanwhile or no slave to get its checksum: missing
            }
        }
        return new RequestFill.SfvCount(present, entries.size());
    }

    @Override
    public Collection<ZipscriptSfvDir> children() throws FileNotFoundException {
        Collection<ZipscriptSfvDir> children = new ArrayList<>();
        for (DirectoryHandle child : _dir.getDirectoriesUnchecked()) {
            children.add(new ZipscriptSfvDir(child));
        }
        return children;
    }

    @Override
    public String path() {
        return _dir.getPath();
    }
}
