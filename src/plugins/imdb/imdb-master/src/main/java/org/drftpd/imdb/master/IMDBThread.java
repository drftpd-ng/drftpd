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
package org.drftpd.imdb.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.imdb.common.IMDBInfo;
import org.drftpd.master.vfs.DirectoryHandle;

/**
 * @author scitz0
 */
public class IMDBThread extends Thread {

    private static final Logger logger = LogManager.getLogger(IMDB.class);

    public IMDBThread() {
        setPriority(Thread.MIN_PRIORITY);
    }

    @Override
    public void run() {
        while (true) {
            try {
                if (Thread.interrupted()) {
                    throw new InterruptedException();
                }
                // Process one item in queue
                IMDBQueueItem item = IMDBConfig.getInstance().getItemToProcess();
                if (item != null) {
                    try {
                        process(item);
                    } finally {
                        IMDBConfig.getInstance().getQueue().done(item);
                    }
                }
                Thread.sleep(IMDBUtils.randomNumber());
            } catch (InterruptedException ie) {
                logger.info("IMDBThread interrupted, thread closing");
                break;
            }
        }
    }

    private void process(IMDBQueueItem item) {
        DirectoryHandle dir = item.dir();
        if (item.kind() == IMDBQueueItem.Kind.NFO) {
            logger.debug("Fetching IMDB data for {}", dir.getPath());
            IMDBInfo info = IMDBUtils.getIMDBInfo(dir, true);
            if (info == null) {
                // NFO without an IMDB link: fall back to the name search if there is no data yet
                IMDBConfig.getInstance().queueNameSearch(dir, true);
            }
        } else if (!IMDBUtils.searchByName(dir, item.announce())) {
            // search.max_per_minute reached: queue it again (behind any NFO)
            IMDBConfig.getInstance().getQueue().done(item);
            IMDBConfig.getInstance().addToQueue(item);
        }
    }
}