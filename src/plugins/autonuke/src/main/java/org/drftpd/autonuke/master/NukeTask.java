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
package org.drftpd.autonuke.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.approve.metadata.Approve;
import org.drftpd.master.commands.nuke.NukeEvent;
import org.drftpd.master.commands.nuke.NukeException;
import org.drftpd.master.commands.nuke.NukeUtils;
import org.drftpd.master.commands.nuke.metadata.NukeData;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.UserFileException;
import org.drftpd.master.vfs.DirectoryHandle;

import java.io.FileNotFoundException;
import java.util.Iterator;
import org.drftpd.master.cron.SafeTimerTask;

/**
 * Task that runs every minute checking nuke queue for items old enough to nuke
 *
 * @author scitz0
 */
public class NukeTask extends SafeTimerTask {
    private static final Logger logger = LogManager.getLogger(NukeTask.class);

    public NukeTask() {
    }

    protected void safeRun() {
        for (Iterator<NukeItem> iter = DirsToNuke.getDirsToNuke().get().iterator(); iter.hasNext(); ) {
            NukeItem ni = iter.next();
            if (System.currentTimeMillis() >= ni.getTime()) {
                DirectoryHandle dir;
                if (ni.isSubdir()) {
                    dir = ni.getDir().getParent();
                } else {
                    dir = ni.getDir();
                }

                boolean isApproved = false;
                try {
                    isApproved = dir.getPluginMetaData(Approve.APPROVE);
                } catch (KeyNotFoundException e) {
                    // This is ok
                } catch (FileNotFoundException e) {
                    // Dir no longer exist, remove it from queue and continue.
                    iter.remove();
                    continue;
                }

                ConfigChain chain = AutoNukeManager.getANC().getConfigChain();
                NukeItem updatedNI;
                if (ni.getHandOverType() == null) {
                    updatedNI = chain.simpleConfigCheck(dir);
                } else {
                    updatedNI = chain.checkAgain(ni, dir);
                    if (updatedNI != null && !isApproved && System.currentTimeMillis() < updatedNI.getTime()) {
                        // Another directory with the same name, it has a delay of its own
                        DirsToNuke.getDirsToNuke().replace(ni, updatedNI);
                        continue;
                    }
                }
                if (updatedNI != null && !isApproved) {
                    // Dir still not ok and not approved, nuke it!
                    if (AutoNukeSettings.getSettings().debug() || updatedNI.debug()) {
                        logger.debug("NukeTask: NUKE {}X {} with reason: {}", updatedNI.getMultiplier(), dir.getPath(), updatedNI.getReason());
                    } else {
                        doNuke(dir, updatedNI.getMultiplier(), updatedNI.getReason());
                    }
                } else {
                    logger.debug("{} was flagged to be nuked but is now ok or set approved, skipping nuke!", dir.getPath());
                }
                iter.remove();
            }
        }
    }

    /**
     * Function to nuke directory.
     *
     * @param multiplier Credit multiplier
     * @param reason     The reason for the nuke
     * @param    dir Directory being nuked
     */
    public void doNuke(DirectoryHandle dir, int multiplier, String reason) {
        User nukeUser;
        try {
            nukeUser = GlobalContext.getGlobalContext().getUserManager().
                    getUserByNameUnchecked(AutoNukeSettings.getSettings().getNukeUser());
        } catch (NoSuchUserException | UserFileException nsue) {
            // Checked on every run, so the stack trace is only logged at debug level
            logger.error("Cannot get nuke user: {}", nsue.getMessage());
            logger.debug("Cannot get nuke user", nsue);
            return;
        }

        NukeData nd;
        try {
            nd = NukeUtils.nuke(dir, multiplier, reason, nukeUser);
        } catch (NukeException e) {
            logger.error(e, e);
            return;
        }

        NukeEvent nuke = new NukeEvent(nukeUser, "NUKE", nd);
        GlobalContext.getEventService().publishAsync(nuke);
    }
}
