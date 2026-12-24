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
import org.drftpd.rulescheck.master.rules.ReleaseFiles;
import org.drftpd.rulescheck.master.rules.ReleaseFiles.Entry;
import org.drftpd.rulescheck.master.rules.ReleaseFiles.Folder;
import org.drftpd.zipscript.common.sfv.SFVInfo;
import org.drftpd.zipscript.common.zip.DizInfo;

import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Lists the files of a release from the virtual file system. It never asks a slave for anything.
 */
final class ReleaseReader {

    /** A release is not nested deeper, and has no more files */
    static final int MAX_DEPTH = 6;
    static final int MAX_INODES = 20000;

    private int _inodes;
    private long _newest;
    private String _uncertain;
    private final ReleaseFiles _files;

    private ReleaseReader(DirectoryHandle release) throws FileNotFoundException {
        Folder root = read(release, "", 0, RulesCheckManager.isHidden(release));
        _files = new ReleaseFiles(root, _uncertain);
    }

    static ReleaseReader read(DirectoryHandle release) throws FileNotFoundException {
        return new ReleaseReader(release);
    }

    ReleaseFiles files() {
        return _files;
    }

    /** @return when the newest file was created, 0 without files */
    long newest() {
        return _newest;
    }

    private void uncertain(String reason) {
        if (_uncertain == null) {
            _uncertain = reason;
        }
    }

    private Folder read(DirectoryHandle dir, String path, int depth, boolean hidden) throws FileNotFoundException {
        List<Entry> files = new ArrayList<>();
        List<Folder> folders = new ArrayList<>();
        for (InodeHandle inode : dir.getInodeHandlesUnchecked()) {
            if (++_inodes > MAX_INODES) {
                uncertain("more than " + MAX_INODES + " files");
                break;
            }
            try {
                if (inode instanceof FileHandle file) {
                    files.add(new Entry(file.getName(), file.getSize(),
                            hidden || RulesCheckManager.isHiddenByItself(file)));
                    _newest = Math.max(_newest, file.creationTime());
                    if (file.isUploading()) {
                        uncertain("an upload is running");
                    } else if (!file.isAvailable()) {
                        uncertain("a file is on a slave that is offline");
                    }
                } else if (inode instanceof DirectoryHandle sub) {
                    if (depth == MAX_DEPTH) {
                        uncertain("directories nested too deep");
                    } else {
                        folders.add(read(sub, (path.isEmpty() ? "" : path + "/") + sub.getName(), depth + 1,
                                hidden || RulesCheckManager.isHiddenByItself(sub)));
                    }
                }
            } catch (FileNotFoundException e) {
                uncertain("files are being moved or deleted");
            }
        }
        // The order of the virtual file system is not defined, the details of a result should be the same every time
        files.sort(Comparator.comparing(Entry::name));
        folders.sort(Comparator.comparing(Folder::name));
        checkComplete(dir, files);
        return new Folder(path, dir.getName(), files, folders, hidden);
    }

    /**
     * @param names the files of the directory, in lower case
     * @return the files of the stored SFV that are not there, empty without an SFV
     */
    static List<String> missingInSfv(DirectoryHandle dir, Set<String> names) throws FileNotFoundException {
        try {
            SFVInfo sfv = dir.getPluginMetaData(SFVInfo.SFVINFO);
            if (sfv.getEntries() != null && sfv.getSFVFileName() != null
                    && names.contains(sfv.getSFVFileName().toLowerCase(Locale.ROOT))) {
                return sfv.getEntries().keySet().stream().filter(n -> !names.contains(n.toLowerCase(Locale.ROOT)))
                        .toList();
            }
        } catch (KeyNotFoundException e) {
            // no sfv
        }
        return List.of();
    }

    /** Uses what zipscript stored on the directory. Without it nothing is known, which is no reason to doubt */
    private void checkComplete(DirectoryHandle dir, List<Entry> files) throws FileNotFoundException {
        Set<String> names = new HashSet<>();
        files.forEach(file -> names.add(file.name().toLowerCase(Locale.ROOT)));
        if (!missingInSfv(dir, names).isEmpty()) {
            uncertain("the release is not complete");
        }
        try {
            DizInfo diz = dir.getPluginMetaData(DizInfo.DIZINFO);
            long zips = names.stream().filter(n -> n.endsWith(".zip")).count();
            if (diz.isValid() && zips > 0 && zips < diz.getTotal()) {
                uncertain("the release is not complete");
            }
        } catch (KeyNotFoundException e) {
            // no zip release
        }
    }
}
