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
package org.drftpd.zipscript.master.flac.vfs;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.InodeHandle;
import org.drftpd.zipscript.common.flac.AsyncResponseFlacInfo;
import org.drftpd.zipscript.common.flac.FlacInfo;
import org.drftpd.zipscript.common.flac.VorbisTag;
import org.drftpd.zipscript.master.flac.event.FlacEvent;
import org.drftpd.zipscript.master.flac.ZipscriptFlacIssuer;

import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * @author norox
 */
public class ZipscriptVFSDataFlac {

    private static final Logger logger = LogManager.getLogger(ZipscriptVFSDataFlac.class);

    private final InodeHandle _inode;

    // raw info of the file as fetched from the slave, kept even if it has no usable tag
    private boolean _fetched;
    private FlacInfo _rawInfo;

    public ZipscriptVFSDataFlac(InodeHandle inode) {
        _inode = inode;
    }

    private static boolean isFLACInfoValid(FlacInfo flacinfo) {
        VorbisTag vorbistag = flacinfo.getVorbisTag();
        if (vorbistag != null && vorbistag.getGenre().length() > 0 && vorbistag.getYear().length() > 0) {
            return true;
        }
        return false;
    }

    public FlacInfo getFlacInfo() throws IOException, NoAvailableSlaveException {
        // If this is a filehandle, we want mp3info for ALL files so it is OK if missing
        // If this is a dirhandle it means no file was processed yet which is also OK
        try {
            if (isFLACInfoValid(getFlacInfoFromInode(_inode))) {
                return getFlacInfoFromInode(_inode);
            }
        } catch (KeyNotFoundException ignore1) {}

        FlacInfo flacinfo = null;
        DirectoryHandle dir = null;

        // There is no existing flacinfo so we need to retrieve it and set it
        if (_inode instanceof DirectoryHandle) {
            // Find the info for the first flac file we come across and use that
            dir = (DirectoryHandle) _inode;

            for (FileHandle file : dir.getFilesUnchecked()) {
                // We only care for files
                if (!file.isFile()) {
                    continue;
                }
                // Only care for files ending in .flac
                if (!file.getName().toLowerCase().endsWith(".flac")) {
                    continue;
                }
                // Ignore any files that are not complete yet
                if (file.isUploading()) {
                    continue;
                }

                if (file.getSize() > 0 && file.getXfertime() != -1) {
                    try {
                        RemoteSlave rslave = file.getASlaveForFunction();
                        logger.debug("Trying to retrieve FLACINFO from slave {} for file {}", rslave, file);
                        String index = getFlacIssuer().issueFlacFileToSlave(rslave, file.getPath());
                        flacinfo = fetchFlacInfoFromIndex(rslave, index);
                    } catch (NoAvailableSlaveException e) {
                        // Not an issue, file was available but slave dropped, try next file
                        logger.debug("No available slave to retrieve FLACINFO for {}, trying next file", file.getPath());
                    } catch (SlaveUnavailableException e) {
                        // okay, it went offline while trying, try next file
                        logger.debug("Slave went offline while retrieving FLACINFO for {}, trying next file", file.getPath());
                    } catch (RemoteIOException e) {
                        // continue, the next flac might work
                        logger.warn("Slave failed to retrieve FLACINFO for {}: {}", file.getPath(), e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
                        logger.debug("Slave failed to retrieve FLACINFO for {}", file.getPath(), e);
                    }
                }

                if (flacinfo != null && isFLACInfoValid(flacinfo)) {
                    // Write the flacinfo metadata for this file as we got it here
                    // If the directory does not have it yet we handle that below
                    file.addPluginMetaData(FlacInfo.FLACINFO, flacinfo);
                    break;
                }
            }
        } else if (_inode instanceof FileHandle) {
            FileHandle file = (FileHandle) _inode;

            // Get Parent (directory)
            dir = file.getParent();

            if (!file.isUploading() && file.getSize() > 0 && file.getXfertime() != -1) {
                try {
                    RemoteSlave rslave = file.getASlaveForFunction();
                    logger.debug("Trying to retrieve FLACINFO from slave {} for file {}", rslave, file);
                    String index = getFlacIssuer().issueFlacFileToSlave(rslave, file.getPath());
                    flacinfo = fetchFlacInfoFromIndex(rslave, index);
                    _fetched = true;
                    _rawInfo = flacinfo;
                } catch (SlaveUnavailableException | RemoteIOException e) {
                    throw new IOException(e.getMessage(), e);
                }
            }

            // No point in continuing if the flacinfo we got is not valid
            if (flacinfo == null || !isFLACInfoValid(flacinfo)) {
                throw new FileNotFoundException("Unable to obtain info for FLAC file");
            }

            // Write the flacinfo metadata for this file as we got it here
            // If the directory does not have it yet we handle that below
            file.addPluginMetaData(FlacInfo.FLACINFO, flacinfo);
        } else {
            throw new IllegalArgumentException("Unsupported Inode passed for FLACINFO extraction");
        }

        FlacInfo dirInfo = updateDirInfo(dir, flacinfo);
        if (dirInfo != null) {
            return dirInfo;
        }
        if (_inode instanceof DirectoryHandle) {
            throw new FileNotFoundException("No usable flac files found in directory");
        }

        // We should not end up here, but safety net just in case
        throw new FileNotFoundException("Unable to obtain info for FLAC file");
    }

    /**
     * Keeps the info for the directory, unless it has a usable one, and announces it. An info without a usable tag
     * is only announced once: it is read again on every CWD and listing, and each of them would announce it.
     * An incomplete tag still replaces one that says less, without an announce.
     *
     * @param flacinfo what was just read, null if nothing was
     * @return the info of the directory, null if there is none
     */
    static FlacInfo updateDirInfo(DirectoryHandle dir, FlacInfo flacinfo) throws FileNotFoundException {
        FlacInfo dirInfo = null;
        try {
            dirInfo = dir.getPluginMetaData(FlacInfo.FLACINFO);
            if (isFLACInfoValid(dirInfo)) {
                return dirInfo;
            }
        } catch (KeyNotFoundException e) {
            // the first info for this directory
        }
        if (flacinfo == null) {
            return null;
        }
        boolean announce = dirInfo == null || isFLACInfoValid(flacinfo);
        if (announce || tagScore(flacinfo) > tagScore(dirInfo)) {
            dir.addPluginMetaData(FlacInfo.FLACINFO, flacinfo);
            GlobalContext.getEventService().publishAsync(new FlacEvent(flacinfo, dir, announce));
        }
        return flacinfo;
    }

    /**
     * How much of its tag a release can use: artist, genre and year (also the SORTED links) count more than
     * album and title (only the search index). 0 for no tag, the slave sends one with empty texts then.
     */
    private static int tagScore(FlacInfo info) {
        VorbisTag tag = info.getVorbisTag();
        if (tag == null) {
            return 0;
        }
        int score = 0;
        for (String text : new String[]{tag.getArtist(), tag.getGenre(), tag.getYear()}) {
            score += text.isEmpty() ? 0 : 3;
        }
        return score + (tag.getAlbum().isEmpty() ? 0 : 1) + (tag.getTitle().isEmpty() ? 0 : 1);
    }

    /**
     * Like {@link #getFlacInfo()} for a file, but for a file without a usable tag (which
     * getFlacInfo rejects) it returns the info of the directory when that has a usable one (the
     * first track of the release decides), else the file's own info. The audio rules need this to
     * treat such a file as having unknown values without failing a release for one untagged track.
     *
     * @return the info to check, null if the slave could not parse the file
     */
    public FlacInfo getFlacInfoForRules() throws IOException, NoAvailableSlaveException {
        try {
            return getFlacInfo();
        } catch (FileNotFoundException e) {
            if (!(_inode instanceof FileHandle) || !_fetched) {
                throw e;
            }
            FlacInfo dirInfo = null;
            try {
                dirInfo = getInfoOf(((FileHandle) _inode).getParent());
            } catch (KeyNotFoundException | FileNotFoundException ignore) {
                // the directory has no info yet
            }
            return pickForRules(dirInfo, _rawInfo);
        }
    }

    /** The usable info of the directory wins over the file's own, untagged one. */
    static FlacInfo pickForRules(FlacInfo validDirInfo, FlacInfo fileInfo) {
        return validDirInfo != null ? validDirInfo : fileInfo;
    }

    private FlacInfo getInfoOf(InodeHandle inode) throws FileNotFoundException, KeyNotFoundException {
        FlacInfo info = getFlacInfoFromInode(inode);
        return isFLACInfoValid(info) ? info : null;
    }

    private FlacInfo getFlacInfoFromInode(InodeHandle vfsInodeHandle) throws FileNotFoundException, KeyNotFoundException {
        return vfsInodeHandle.getPluginMetaData(FlacInfo.FLACINFO);
    }

    private FlacInfo fetchFlacInfoFromIndex(RemoteSlave rslave, String index) throws RemoteIOException, SlaveUnavailableException {
        return ((AsyncResponseFlacInfo) rslave.fetchResponse(index)).getFlacInfo();
    }

    private ZipscriptFlacIssuer getFlacIssuer() {
        return (ZipscriptFlacIssuer) GlobalContext.getGlobalContext().getSlaveManager().getProtocolCentral().getIssuerForClass(ZipscriptFlacIssuer.class);
    }
}
