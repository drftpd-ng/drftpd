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
package org.drftpd.find.master.action;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.io.PermissionDeniedException;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.ImproperUsageException;
import org.drftpd.master.commands.nuke.NukeUtils;
import org.drftpd.master.event.UploadRevokedEvent;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.UserFileException;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.InodeHandle;

import java.io.FileNotFoundException;

/**
 * @author scitz0
 * @version $Id$
 */
public class DeleteAction implements ActionInterface {
    public static final Logger logger = LogManager.getLogger(DeleteAction.class);

    private boolean _failed;

    @Override
    public String name() {
        return "Delete";
    }

    @Override
    public void initialize(String action, String[] args) throws ImproperUsageException {
    }

    private String doDELE(CommandRequest request, InodeHandle inode) {
        String reply = "";
        try {
            // check permission
            User user = request.getSession().getUserNull(request.getUser());

            // Only a file takes back credits and stats, and its details are read before it is gone.
            // In a nuked release the nuke took them already.
            UploadRevokedEvent revoked = null;
            if (inode.isFile() && !NukeUtils.isInNukedDirectory(inode.getParent())) {
                FileHandle file = (FileHandle) inode;
                revoked = new UploadRevokedEvent(file.getParent(), file.getName(), file.getUsername(),
                        file.getSize(), file.getXfertime(), file.lastModified());
            }

            try {
                inode.delete(user);
            } catch (PermissionDeniedException e) {
                _failed = true;
                return "Access denied for " + inode.getPath();
            }

            reply = "Deleted " + inode.getPath();

            if (revoked != null) {
                // The statistics plugin takes the upload back, with creditcheck and nostatsup as for DELE
                GlobalContext.getEventService().publish(revoked);
                reply += missingUploader(revoked.getUsername());
            }
        } catch (FileNotFoundException e) {
            logger.error("The file was there and now it's gone, how?", e);
        }

        return reply;
    }

    private String missingUploader(String username) {
        try {
            GlobalContext.getGlobalContext().getUserManager().getUserByName(username);
            return "";
        } catch (NoSuchUserException e) {
            _failed = true;
            return " - User " + username + " does not exist, cannot remove credits on deletion";
        } catch (UserFileException e) {
            _failed = true;
            return " - Error updating credits & stats: " + e.getMessage();
        }
    }

    @Override
    public boolean execInDirs() {
        return false;
    }

    @Override
    public boolean execInFiles() {
        return true;
    }

    @Override
    public boolean failed() {
        return _failed;
    }

    @Override
    public String exec(CommandRequest request, InodeHandle file) {
        return doDELE(request, file);
    }
}
