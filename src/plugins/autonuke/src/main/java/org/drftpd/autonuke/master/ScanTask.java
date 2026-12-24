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

import org.drftpd.autonuke.master.DirsToCheck.HandOver;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.master.commands.approve.metadata.Approve;
import org.drftpd.master.vfs.DirectoryHandle;

import java.io.FileNotFoundException;
import java.util.Iterator;
import org.drftpd.master.cron.SafeTimerTask;

/**
 * Task that runs every minute checking scan queue for items old enough to scan
 * for either incomplete, missing or empty according to nuke configuration
 *
 * @author scitz0
 */
public class ScanTask extends SafeTimerTask {

    public ScanTask() {
    }

    protected void safeRun() {
        for (Iterator<DirectoryHandle> iter = DirsToCheck.getDirsToCheck().get().iterator(); iter.hasNext(); ) {
            DirectoryHandle dir = iter.next();

            if (isGoneOrApproved(dir) || AutoNukeManager.getANC().checkConfigs(dir)) {
                iter.remove();
            }
        }
        for (Iterator<HandOver> iter = DirsToCheck.getDirsToCheck().getHandedOver().iterator(); iter.hasNext(); ) {
            HandOver handOver = iter.next();
            if (isGoneOrApproved(handOver.dir()) || AutoNukeManager.getANC().getConfigChain()
                    .checkHandedOver(handOver.dir(), handOver.type())) {
                iter.remove();
            }
        }
    }

    private static boolean isGoneOrApproved(DirectoryHandle dir) {
        try {
            return dir.getPluginMetaData(Approve.APPROVE);
        } catch (KeyNotFoundException e) {
            // This is ok
            return false;
        } catch (FileNotFoundException e) {
            // Dir no longer exist, remove it from queue and continue.
            return true;
        }
    }

}
