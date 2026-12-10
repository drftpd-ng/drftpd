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

import org.drftpd.imdb.common.IMDBInfo;
import org.drftpd.imdb.master.vfs.IMDBVFSDataNFO;
import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.vfs.DirectoryHandle;

/**
 * @author scitz0
 */
public class IMDBPrintThread extends Thread {
    private final DirectoryHandle _dir;
    private final SectionInterface _section;
    private final boolean _acceptSearch;

    public IMDBPrintThread(DirectoryHandle dir, SectionInterface section) {
        this(dir, section, false);
    }

    /**
     * @param acceptSearch also announce data found by name search. After an NFO upload this is false:
     *                     the search result was announced on MKD, so wait for the NFO's own data.
     */
    public IMDBPrintThread(DirectoryHandle dir, SectionInterface section, boolean acceptSearch) {
        setPriority(Thread.MIN_PRIORITY);
        _dir = dir;
        _section = section;
        _acceptSearch = acceptSearch;
    }

    /** Seconds to wait for IMDB data, as before 5.0 */
    static final int WAIT_SECONDS = 20;
    /** Longer wait while the NFO of the directory is still queued or being read */
    static final int MAX_WAIT_SECONDS = 120;

    /**
     * @return true if this data should be announced: always after a PRE; after an NFO upload only
     * data from the NFO that was not announced already (an NFO confirming a search result keeps the
     * score of the search, which was announced on MKD)
     */
    static boolean announceable(IMDBInfo imdbInfo, boolean acceptSearch) {
        if (imdbInfo == null) {
            return false;
        }
        return acceptSearch || (!imdbInfo.isFromSearch() && imdbInfo.getScore() == null);
    }

    static boolean keepWaiting(int seconds, boolean nfoPending) {
        return seconds < WAIT_SECONDS || (nfoPending && seconds < MAX_WAIT_SECONDS);
    }

    private boolean usable(IMDBInfo imdbInfo) {
        return announceable(imdbInfo, _acceptSearch);
    }

    @Override
    public void run() {
        IMDBVFSDataNFO imdbData = new IMDBVFSDataNFO(_dir);
        IMDBInfo imdbInfo = imdbData.getIMDBInfoFromCache();
        int sleep = 0; // Time to wait for IMDB data
        while (!usable(imdbInfo)
                && keepWaiting(sleep, IMDBConfig.getInstance().getQueue().isNfoPending(_dir.getPath()))) {
            sleep++;
            try {
                sleep(1000);
            } catch (InterruptedException ie) {
                // Thread interrupted
                break;
            }
            imdbInfo = imdbData.getIMDBInfoFromCache();
        }
        if (usable(imdbInfo)) {
            IMDBUtils.publishEvent(imdbInfo, _dir, _section);
        }
    }
}