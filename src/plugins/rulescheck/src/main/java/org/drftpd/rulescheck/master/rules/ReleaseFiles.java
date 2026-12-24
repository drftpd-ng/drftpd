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
package org.drftpd.rulescheck.master.rules;

import java.util.List;

/**
 * What the pack.* checks see of a release: names and sizes from the virtual file system.
 *
 * @param root      the release directory
 * @param uncertain why the listing cannot be trusted now (running upload, slave offline, release not complete), null
 *                  if it can. The pack.* rules then give no result
 */
public record ReleaseFiles(Folder root, String uncertain) {

    /** @param path relative to the release, empty for the release directory itself */
    public record Folder(String path, String name, List<Entry> files, List<Folder> folders, boolean hidden) {

        public Folder(String path, String name, List<Entry> files, List<Folder> folders) {
            this(path, name, files, folders, false);
        }
    }

    /** @param hidden the name must not be repeated anywhere, a privpath rule hides the file or a directory above it */
    public record Entry(String name, long size, boolean hidden) {

        public Entry(String name, long size) {
            this(name, size, false);
        }

        String shownName() {
            return hidden ? "a hidden file" : name;
        }
    }
}
