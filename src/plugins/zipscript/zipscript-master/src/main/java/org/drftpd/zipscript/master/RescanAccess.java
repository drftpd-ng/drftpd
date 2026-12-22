/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */
package org.drftpd.zipscript.master;

import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.InodeHandle;
import org.drftpd.master.vfs.LinkHandle;
import org.drftpd.common.io.PermissionDeniedException;
import org.drftpd.slave.exceptions.FileExistsException;

import java.io.FileNotFoundException;

/**
 * SITE RESCAN removes and renames files on behalf of the user who ran it, so it must obey the same VFS rules as
 * DELE and RNFR/RNTO (privpath, delete / deleteown, rename / renameown) and never use the unchecked calls.
 */
public final class RescanAccess {

    private RescanAccess() {
    }

    /**
     * Resolves a path typed by the user from the current directory the way the VFS does ("..", case, links inside
     * the path), checking privpath on the real path. A link is followed to its target, which must be visible too.
     *
     * @return the real handle, or null when there is no user
     * @throws FileNotFoundException when it does not exist or is hidden from the user
     */
    public static InodeHandle resolve(DirectoryHandle currentDirectory, String path, User user) throws FileNotFoundException {
        if (user == null) {
            return null;
        }
        InodeHandle inode = currentDirectory.getInodeHandle(path, user);
        if (inode.isLink()) {
            inode = ((LinkHandle) inode).getTargetInode(user);
        }
        return inode;
    }

    /**
     * True when the path can be seen by the user (it exists and is not hidden by privpath).
     * A missing user never sees anything.
     */
    public static boolean isVisible(InodeHandle inode, User user) {
        if (user == null) {
            return false;
        }
        try {
            return !inode.isHidden(user);
        } catch (FileNotFoundException e) {
            return false;
        }
    }

    /**
     * Deletes the file with the permissions of the user (same checks as DELE).
     *
     * @return true if the file is gone, false if the user is not allowed to delete it (the file is left alone)
     * @throws FileNotFoundException if the file does not exist (anymore)
     */
    public static boolean deleteAs(FileHandle file, User user) throws FileNotFoundException {
        try {
            file.delete(user);
            return true;
        } catch (PermissionDeniedException e) {
            return false;
        }
    }

    /**
     * Renames the file with the permissions of the user (same checks as RNFR/RNTO).
     *
     * @return true if renamed, false if the user is not allowed to (the file is left alone)
     */
    public static boolean renameAs(FileHandle file, FileHandle target, User user)
            throws FileNotFoundException, FileExistsException {
        try {
            file.renameTo(user, target);
            return true;
        } catch (PermissionDeniedException e) {
            return false;
        }
    }
}
