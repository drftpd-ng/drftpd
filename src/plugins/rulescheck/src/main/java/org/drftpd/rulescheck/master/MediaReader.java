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
package org.drftpd.rulescheck.master;

import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.InodeHandle;
import org.drftpd.mediainfo.common.MediaInfo;
import org.drftpd.rulescheck.master.rules.MediaFiles;
import org.drftpd.rulescheck.master.rules.MediaFiles.MediaFile;

import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Reads what the mediainfo plugin stored on the files of a release. Needs the classes of that plugin.
 */
final class MediaReader {

    /** Files that mediainfo should have read. Others count too when mediainfo has read one of the same kind */
    private static final Set<String> VIDEO = Set.of("avi", "divx", "m2ts", "m4v", "mkv", "mov", "mp4", "mpeg", "mpg",
            "mts", "ogm", "ts", "vob", "webm", "wmv");

    private final List<MediaFile> _files = new ArrayList<>();
    private final Set<String> _readExtensions = new HashSet<>(VIDEO);
    private final Set<String> _unreadExtensions = new HashSet<>();
    private String _uncertain;

    private MediaReader() {
    }

    static MediaFiles read(DirectoryHandle release) throws FileNotFoundException {
        MediaReader reader = new MediaReader();
        reader.read(release, 0);
        reader._unreadExtensions.retainAll(reader._readExtensions);
        if (!reader._unreadExtensions.isEmpty()) {
            reader._uncertain = "a media file has no data";
        }
        return new MediaFiles(reader._files, reader._uncertain);
    }

    private static String extension(String name) {
        return name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    private void read(DirectoryHandle dir, int depth) throws FileNotFoundException {
        Set<String> names = new HashSet<>();
        for (InodeHandle inode : dir.getInodeHandlesUnchecked()) {
            try {
                if (inode instanceof FileHandle file) {
                    names.add(file.getName().toLowerCase(Locale.ROOT));
                    read(file);
                } else if (inode instanceof DirectoryHandle sub) {
                    if (depth < ReleaseReader.MAX_DEPTH) {
                        read(sub, depth + 1);
                    } else {
                        _uncertain = "directories nested too deep";
                    }
                }
            } catch (FileNotFoundException e) {
                _uncertain = "files are being moved or deleted";
            }
        }
        // A media file that is still to come
        ReleaseReader.missingInSfv(dir, names).forEach(name -> _unreadExtensions.add(extension(name)));
    }

    private void read(FileHandle file) throws FileNotFoundException {
        MediaInfo info;
        try {
            info = file.getPluginMetaData(MediaInfo.MEDIAINFO);
        } catch (KeyNotFoundException e) {
            info = null;
        }
        if (info == null) {
            _unreadExtensions.add(extension(file.getName()));
            return;
        }
        _readExtensions.add(extension(file.getName()));
        if (file.isUploading() || !info.getSampleOk() || info.getChecksum() != file.getCheckSumCached()) {
            _uncertain = "a media file is damaged, being uploaded or was replaced";
        } else {
            _files.add(new MediaFile(info.getGeneralInfo(), info.getVideoInfos(), info.getAudioInfos()));
        }
    }
}
