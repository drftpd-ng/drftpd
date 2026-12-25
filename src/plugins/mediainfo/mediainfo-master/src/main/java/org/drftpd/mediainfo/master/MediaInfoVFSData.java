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
package org.drftpd.mediainfo.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.mediainfo.common.AsyncResponseMediaInfo;
import org.drftpd.mediainfo.common.MediaInfo;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * @author scitz0
 */
public class MediaInfoVFSData {

    private static final Logger logger = LogManager.getLogger(MediaInfoVFSData.class);

    static final long WARN_INTERVAL_MILLIS = 3_600_000L;

    /** Slave name to the time of the last "sent no media info" warning. */
    private static final ConcurrentHashMap<String, Long> LAST_WARNING = new ConcurrentHashMap<>();

    /** An answer without media info that took at least this long is remembered. A search for a missing MediaInfo is faster. */
    static final long SLOW_MILLIS = 15_000L;

    static final long SLOW_REMEMBERED_MILLIS = 600_000L;

    static final int SLOW_MAX_FILES = 1000;

    /**
     * Files that MediaInfo worked on for long without a result, to the time of that. Without this a file that makes
     * MediaInfo hang would make every listing of its directory wait for the time limit.
     */
    private static final ConcurrentHashMap<String, Long> SLOW_FILES = new ConcurrentHashMap<>();

    private final FileHandle _file;

    public MediaInfoVFSData(FileHandle file) {
        _file = file;
    }

    private boolean isMediaInfoValid(MediaInfo mediaInfo) {
        if (mediaInfo == null) {
            return false;
        }
        try {
            if (_file.exists()) {
                if (_file.getCheckSum() == mediaInfo.getChecksum()) {
                    return true;
                }
            }
        } catch (FileNotFoundException | NoAvailableSlaveException e) {
            // Fine, file no longer exists or issue with slave
        }
        return false;
    }

    public MediaInfo getMediaInfo() throws IOException, NoAvailableSlaveException, SlaveUnavailableException {
        try {
            MediaInfo inodeMediaInfo = null;
            try {
                inodeMediaInfo = getMediaInfoFromInode(_file);
            } catch (KeyNotFoundException ignore1) {
                logger.debug("No MediaInfo found in inode for file: {}", _file);
            }
            if (isMediaInfoValid(inodeMediaInfo)) {
                logger.debug("Valid MediaInfo found in inode for file: {}", _file);
                return inodeMediaInfo;
            } else {
                logger.debug("No valid MediaInfo in inode for file: {} (inodeMediaInfo: {})", _file, inodeMediaInfo);
            }
            // Make sure there is no mediainfo registered
            _file.removePluginMetaData(MediaInfo.MEDIAINFO);
        } catch (Exception e) {
            logger.warn("Exception while checking inode MediaInfo for file {}: {}", _file, e.getMessage(), e);
        }

        MediaInfo mediainfo = null;

        // Make sure the file is not still uploading, has size and transfer time
        if (_file.isUploading()) {
            logger.debug("File is still uploading: {}", _file);
        }
        if (_file.getSize() <= 0) {
            logger.debug("File size is zero or negative: {} (size: {})", _file, _file.getSize());
        }
        if (_file.getXfertime() == -1) {
            logger.debug("File xfertime is -1: {}", _file);
        }
        if (!_file.isUploading() && _file.getSize() > 0 && _file.getXfertime() != -1) {
            String slowKey = _file.getPath() + " " + _file.getSize() + " " + _file.lastModified();
            if (isSlow(slowKey, System.currentTimeMillis())) {
                throw new NoMediaInfoFromSlaveException("MediaInfo took too long for " + _file.getPath()
                        + " a short time ago, not asked again yet");
            }
            try {
                RemoteSlave rslave = _file.getASlaveForFunction();
                logger.debug("Trying to retrieve MEDIAINFO from slave {} for file {}", rslave, _file);
                long start = System.nanoTime();
                mediainfo = requestMediaInfo(rslave);
                logger.debug("Fetched MediaInfo from slave {} for file {}: {}", rslave, _file, mediainfo);
                if (mediainfo == null) {
                    // nothing is stored, so the slave is asked again next time, or in some minutes when it was slow
                    rememberSlow(slowKey, (System.nanoTime() - start) / 1_000_000L, System.currentTimeMillis());
                    logNoMediaInfo(rslave.getName());
                    throw new NoMediaInfoFromSlaveException("Slave " + rslave.getName() + " sent no media info for " + _file.getPath());
                }
            } catch (NoMediaInfoFromSlaveException e) {
                throw e;
            } catch (NoAvailableSlaveException e) {
                // Not an issue, file was available but slave dropped
                logger.warn("No available slave for file {}: {}", _file, e.getMessage());
                logger.debug("No available slave for file {}", _file, e);
            } catch (SlaveUnavailableException e) {
                // okay, it went offline while trying, try next file
                logger.warn("Slave unavailable while fetching MediaInfo for file {}: {}", _file, e.getMessage());
                logger.debug("Slave unavailable while fetching MediaInfo for file {}", _file, e);
            } catch (RemoteIOException e) {
                logger.error("RemoteIOException while fetching MediaInfo for file {}: {}", _file, e.getMessage());
                logger.debug("RemoteIOException while fetching MediaInfo for file {}", _file, e);
                throw new IOException(e.getMessage(), e);
            } catch (Exception e) {
                logger.error("Unexpected exception while fetching MediaInfo for file {}: {}", _file, e.getMessage(), e);
            }

            if (mediainfo != null) {
                // Check if the sample is not OK (file was invalid and deleted on slave)
                if (!mediainfo.getSampleOk()) {
                    logger.warn("MediaInfo indicates file {} is invalid (sampleOk=false). File should have been deleted on slave.", _file);
                    // Try to remove the file from the VFS if it still exists
                    try {
                        if (_file.exists()) {
                            _file.deleteUnchecked();
                            logger.warn("File {} removed from VFS after invalid MediaInfo.", _file);
                        }
                    } catch (Exception e) {
                        logger.error("Failed to remove file {} from VFS after invalid MediaInfo: {}", _file, e.getMessage(), e);
                    }
                    throw new SlaveUnavailableException("File was invalid and has been deleted: "+_file);
                }
                
                logger.debug("Fetched valid MediaInfo from slave for file: {}", _file);
                // Add data to mediainfo
                mediainfo.setChecksum(_file.getCheckSum());
                mediainfo.setFileName(_file.getName());

                // Write the mediainfo metadata for this file as we got it here
                _file.addPluginMetaData(MediaInfo.MEDIAINFO, mediainfo);

                return mediainfo;
            } else {
                logger.debug("Fetched MediaInfo from slave is null for file: {}", _file);
            }
        }

        // If we get here we did not get valid mediainfo
        logger.error("No valid MediaInfo could be retrieved for file: {}. Throwing SlaveUnavailableException.", _file);
        throw new SlaveUnavailableException("No slave for media file available");
    }

    /**
     * A slave without MediaInfo sends nothing for every file it is asked about, and a directory listing asks again:
     * one warning per slave in {@link #WARN_INTERVAL_MILLIS} is enough.
     */
    private static void logNoMediaInfo(String slave) {
        if (warnAgain(slave, System.currentTimeMillis())) {
            logger.warn("Slave {} sent no media info for a file: MediaInfo is missing there or can't read the file,"
                    + " the log of the slave tells. Not logged again for this slave for an hour", slave);
        }
    }

    static boolean isSlow(String key, long now) {
        Long since = SLOW_FILES.get(key);
        return since != null && now - since < SLOW_REMEMBERED_MILLIS;
    }

    static void rememberSlow(String key, long tookMillis, long now) {
        if (tookMillis < SLOW_MILLIS) {
            return;
        }
        if (SLOW_FILES.size() >= SLOW_MAX_FILES) {
            SLOW_FILES.values().removeIf(since -> now - since >= SLOW_REMEMBERED_MILLIS);
            if (SLOW_FILES.size() >= SLOW_MAX_FILES) {
                SLOW_FILES.clear();
            }
        }
        SLOW_FILES.put(key, now);
    }

    static boolean warnAgain(String slave, long now) {
        Long last = LAST_WARNING.get(slave);
        if (last != null && now - last < WARN_INTERVAL_MILLIS) {
            return false;
        }
        LAST_WARNING.put(slave, now);
        return true;
    }

    private MediaInfo getMediaInfoFromInode(FileHandle vfsFileHandle) throws FileNotFoundException, KeyNotFoundException {
        return vfsFileHandle.getPluginMetaData(MediaInfo.MEDIAINFO);
    }

    private MediaInfo fetchMediaInfoFromIndex(RemoteSlave rslave, String index) throws RemoteIOException, SlaveUnavailableException {
        return ((AsyncResponseMediaInfo) rslave.fetchResponse(index)).getMediaInfo();
    }

    /** Seam for tests. */
    MediaInfo requestMediaInfo(RemoteSlave rslave) throws RemoteIOException, SlaveUnavailableException {
        String index = getMediaInfoIssuer().issueMediaFileToSlave(rslave, _file.getPath());
        return fetchMediaInfoFromIndex(rslave, index);
    }

    private MediaInfoIssuer getMediaInfoIssuer() {
        return (MediaInfoIssuer) GlobalContext.getGlobalContext().getSlaveManager().getProtocolCentral().getIssuerForClass(MediaInfoIssuer.class);
    }
}
