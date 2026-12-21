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

import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.ObjectNotValidException;
import org.drftpd.zipscript.common.sfv.SFVInfo;
import org.drftpd.zipscript.master.sfv.vfs.ZipscriptVFSDataSFV;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * {@link RequestFill.Dir} backed by the zipscript SFV data of a directory. This is the only class of the
 * request plugin that uses the zipscript plugin; if that plugin is not installed, using this class throws a
 * {@link LinkageError} and SITE REQFILLED falls back to the size check.
 * <p>
 * Like the zipscript, one SFV is read per directory: the one the zipscript stored for it (the first
 * finished .sfv file). File checksums are only taken from the VFS (0 = not verified), no slave is asked to
 * compute one. The SFV itself is read from the zipscript data stored on the directory; only if the
 * zipscript has not stored it yet is it read through the zipscript, which asks a slave to parse the .sfv.
 * The owner of that .sfv file and of the files of the directory decide whether the SFV is trusted, see
 * {@link RequestFill#sfvTrust}. An .sfv file that is not finished cannot be read, so only its owner and the
 * files of the directory decide whether it blocks, see {@link RequestFill#ignorePendingSfv}. Each such .sfv
 * file is judged, and the directory blocks if any of them blocks, see {@link RequestFill#ignorePendingSfvs}.
 */
final class ZipscriptSfvDir implements RequestFill.Dir {

    private final DirectoryHandle _dir;

    ZipscriptSfvDir(DirectoryHandle dir) {
        _dir = dir;
    }

    @Override
    public RequestFill.SfvCount sfv() throws Exception {
        List<RequestFill.DirFile> files = new ArrayList<>();
        boolean hasSfv = false;
        List<RequestFill.PendingSfv> pending = new ArrayList<>();
        for (FileHandle file : _dir.getFilesUnchecked()) {
            try {
                if (!file.isFile()) {
                    continue;
                }
                boolean uploading = file.isUploading();
                if (file.getName().toLowerCase().endsWith(".sfv")) {
                    if (uploading || file.getSize() <= 0 || file.getXfertime() == -1) {
                        pending.add(new RequestFill.PendingSfv(file.getPath(), file.getUsername()));
                    } else {
                        hasSfv = true;
                    }
                }
                files.add(new RequestFill.DirFile(file.getName(), file.getSize(), uploading, file.getCheckSumCached(),
                        file.getUsername()));
            } catch (FileNotFoundException e) {
                // vanished meanwhile: missing
            }
        }
        if (!pending.isEmpty()) {
            // blocks (throws) unless no owner of them is the main uploader of the files that are there
            RequestFill.SfvCount ignored = RequestFill.ignorePendingSfvs(files, pending);
            if (!hasSfv) {
                return ignored;
            }
        }
        if (!hasSfv) {
            return null;
        }
        SFVInfo info = sfvInfo();
        return RequestFill.countSfv(info.getEntries(), files, owner(files, info.getSFVFileName()));
    }

    /**
     * The .sfv file is found by its name as the zipscript stored it; if no file has exactly that name, a file
     * whose name differs only in case is taken, so that the SFV is not ignored as UNKNOWN_OWNER for that.
     *
     * @return the owner of the .sfv file the SFV was read from, null if it is not there any more
     */
    static String owner(List<RequestFill.DirFile> files, String sfvName) {
        if (sfvName == null) {
            return null;
        }
        RequestFill.DirFile otherCase = null;
        for (RequestFill.DirFile f : files) {
            if (f.name().equals(sfvName)) {
                return f.owner();
            }
            if (otherCase == null && f.name().equalsIgnoreCase(sfvName)) {
                otherCase = f;
            }
        }
        return otherCase == null ? null : otherCase.owner();
    }

    /**
     * @return the SFV data stored by the zipscript if it still matches the .sfv file, otherwise what the
     * zipscript reads now (a slave call)
     */
    private SFVInfo sfvInfo() throws Exception {
        try {
            SFVInfo info = _dir.getPluginMetaData(SFVInfo.SFVINFO);
            FileHandle sfvFile = _dir.getFileUnchecked(info.getSFVFileName());
            long crc = sfvFile.getCheckSumCached();
            if (crc != 0L && crc == info.getChecksum()) {
                return info;
            }
        } catch (KeyNotFoundException | FileNotFoundException | ObjectNotValidException e) {
            // not stored yet, or for an .sfv that is gone: let the zipscript read it
        }
        try {
            return new ZipscriptVFSDataSFV(_dir).getSFVInfo();
        } catch (FileNotFoundException e) {
            // a finished .sfv is there but the zipscript found none (it vanished meanwhile)
            throw new IOException("No readable SFV in " + _dir.getPath(), e);
        }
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
