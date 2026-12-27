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
package org.drftpd.master.vfs;

import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * The inode exists, but its file on the disk of the master can't be read at the moment. For most callers that is the
 * same as an inode that does not exist.
 */
public class UnreadableInodeException extends FileNotFoundException {

    public UnreadableInodeException(String path, IOException cause) {
        super("Unable to read " + path);
        initCause(cause);
    }
}
