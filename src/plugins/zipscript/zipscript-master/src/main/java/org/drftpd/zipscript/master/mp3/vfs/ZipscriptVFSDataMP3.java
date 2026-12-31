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
package org.drftpd.zipscript.master.mp3.vfs;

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
import org.drftpd.zipscript.common.mp3.AsyncResponseMP3Info;
import org.drftpd.zipscript.common.mp3.ID3Tag;
import org.drftpd.zipscript.common.mp3.MP3Info;
import org.drftpd.zipscript.master.mp3.event.MP3Event;
import org.drftpd.zipscript.master.mp3.ZipscriptMP3Issuer;

import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * @author djb61
 * @version $Id$
 */
public class ZipscriptVFSDataMP3 {

    private static final Logger logger = LogManager.getLogger(ZipscriptVFSDataMP3.class);

    private final InodeHandle _inode;

    // raw info of the file as fetched from the slave, kept even if it has no usable tag
    private boolean _fetched;
    private MP3Info _rawInfo;

    public ZipscriptVFSDataMP3(InodeHandle inode) {
        _inode = inode;
    }

    private static boolean isMP3InfoValid(MP3Info mp3info) {
        ID3Tag id3 = mp3info.getID3Tag();
        if (id3 != null && id3.getGenre().length() > 0 && id3.getYear().length() > 0) {
            return true;
        }
        return false;
    }

    public MP3Info getMP3Info() throws IOException, NoAvailableSlaveException {
        // If this is a filehandle, we want mp3info for ALL files so it is OK if missing
        // If this is a dirhandle it means no file was processed yet which is also OK
        try {
            if (isMP3InfoValid(getMP3InfoFromInode(_inode))) {
                return getMP3InfoFromInode(_inode);
            }
        } catch (KeyNotFoundException ignore1) {}

        // There is no existing mp3info so we need to retrieve it and set it
        MP3Info mp3info = null;
        DirectoryHandle dir = null;

        if (_inode instanceof DirectoryHandle) {
            // Find the info for the first mp3 file we come across and use that
            dir = (DirectoryHandle) _inode;

            for (FileHandle file : dir.getFilesUnchecked()) {
                // We only care for files
                if (!file.isFile()) {
                    continue;
                }
                // Only care for files ending in .mp3
                if (!file.getName().toLowerCase().endsWith(".mp3")) {
                    continue;
                }
                // Ignore any files that are not complete yet
                if (file.isUploading()) {
                    continue;
                }

                if (file.getSize() > 0 && file.getXfertime() != -1) {
                    try {
                        RemoteSlave rslave = file.getASlaveForFunction();
                        logger.debug("Trying to retrieve MP3INFO from slave {} for file {}", rslave, file);
                        String index = getMP3Issuer().issueMP3FileToSlave(rslave, file.getPath());
                        mp3info = fetchMP3InfoFromIndex(rslave, index);
                    } catch (NoAvailableSlaveException e) {
                        // Not an issue, file was available but slave dropped, try next file
                        logger.debug("No available slave to retrieve MP3INFO for {}, trying next file", file.getPath());
                    } catch (SlaveUnavailableException e) {
                        // okay, it went offline while trying, try next file
                        logger.debug("Slave went offline while retrieving MP3INFO for {}, trying next file", file.getPath());
                    } catch (RemoteIOException e) {
                        // continue, the next mp3 might work
                        logger.warn("Slave failed to retrieve MP3INFO for {}: {}", file.getPath(), e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
                        logger.debug("Slave failed to retrieve MP3INFO for {}", file.getPath(), e);
                    }
                }

                if (mp3info != null && isMP3InfoValid(mp3info)) {
                    // Write the mp3info metadata for this file as we got it here
                    // If the directory does not have it yet we handle that below
                    file.addPluginMetaData(MP3Info.MP3INFO, mp3info);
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
                    logger.debug("Trying to retrieve MP3INFO from slave {} for file {}", rslave, file);
                    String index = getMP3Issuer().issueMP3FileToSlave(rslave, file.getPath());
                    mp3info = fetchMP3InfoFromIndex(rslave, index);
                    _fetched = true;
                    _rawInfo = mp3info;
                } catch (SlaveUnavailableException | RemoteIOException e) {
                    throw new IOException(e.getMessage(), e);
                }
            }

            // No point in continuing if the mp3info we got is not valid
            if (mp3info == null || !isMP3InfoValid(mp3info)) {
                throw new FileNotFoundException("Unable to obtain info for MP3 file");
            }

            // Write the mp3info metadata for this file as we got it here
            // If the directory does not have it yet we handle that below
            file.addPluginMetaData(MP3Info.MP3INFO, mp3info);
        } else {
            throw new IllegalArgumentException("Unsupported Inode passed for MP3INFO extraction");
        }

        MP3Info dirInfo = updateDirInfo(dir, mp3info);
        if (dirInfo != null) {
            return dirInfo;
        }
        if (_inode instanceof DirectoryHandle) {
            throw new FileNotFoundException("No usable mp3 files found in directory");
        }

        // We should not end up here, but safety net just in case
        throw new FileNotFoundException("Unable to obtain info for MP3 file");
    }

    /**
     * Keeps the info for the directory, unless it has a usable one, and announces it. An info without a usable tag
     * is only announced once: it is read again on every CWD and listing, and each of them would announce it.
     * An incomplete tag still replaces one that says less, or no tag at all, without an announce.
     *
     * @param mp3info what was just read, null if nothing was
     * @return the info of the directory, null if there is none
     */
    static MP3Info updateDirInfo(DirectoryHandle dir, MP3Info mp3info) throws FileNotFoundException {
        MP3Info dirInfo = null;
        try {
            dirInfo = dir.getPluginMetaData(MP3Info.MP3INFO);
            if (isMP3InfoValid(dirInfo)) {
                return dirInfo;
            }
        } catch (KeyNotFoundException e) {
            // the first info for this directory
        }
        if (mp3info == null) {
            return null;
        }
        boolean announce = dirInfo == null || isMP3InfoValid(mp3info);
        if (announce || tagScore(mp3info) > tagScore(dirInfo)) {
            dir.addPluginMetaData(MP3Info.MP3INFO, mp3info);
            GlobalContext.getEventService().publishAsync(new MP3Event(mp3info, dir, announce));
        }
        return mp3info;
    }

    /**
     * How much of its tag a release can use: artist, genre and year (also the SORTED links) count more than
     * album and title (only the search index). 0 for no tag.
     */
    private static int tagScore(MP3Info info) {
        ID3Tag tag = info.getID3Tag();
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
     * Like {@link #getMP3Info()} for a file, but for a file without a usable tag (which
     * getMP3Info rejects) it returns the info of the directory when that has a usable one (the
     * first track of the release decides), else the file's own info. The audio rules need this to
     * treat such a file as having unknown values without failing a release for one untagged track.
     *
     * @return the info to check, null if the slave could not parse the file
     */
    public MP3Info getMP3InfoForRules() throws IOException, NoAvailableSlaveException {
        try {
            return getMP3Info();
        } catch (FileNotFoundException e) {
            if (!(_inode instanceof FileHandle) || !_fetched) {
                throw e;
            }
            MP3Info dirInfo = null;
            try {
                dirInfo = getInfoOf(((FileHandle) _inode).getParent());
            } catch (KeyNotFoundException | FileNotFoundException ignore) {
                // the directory has no info yet
            }
            return pickForRules(dirInfo, _rawInfo);
        }
    }

    /**
     * The tag (genre, year) of a usable directory info wins over the file's own, untagged one, but
     * the bitrate and encoding are the file's own when it has them: they come from its audio frames.
     * A file the slave could not parse keeps the directory's bitrate, so the bitrate rule still applies.
     */
    static MP3Info pickForRules(MP3Info validDirInfo, MP3Info fileInfo) {
        if (validDirInfo == null) {
            return fileInfo;
        }
        MP3Info merged = new MP3Info();
        merged.setID3Tag(validDirInfo.getID3Tag());
        MP3Info frames = fileInfo != null ? fileInfo : validDirInfo;
        merged.setBitrate(frames.getBitrate());
        merged.setEncodingtype(frames.getEncodingtype());
        return merged;
    }

    private MP3Info getInfoOf(InodeHandle inode) throws FileNotFoundException, KeyNotFoundException {
        MP3Info info = getMP3InfoFromInode(inode);
        return isMP3InfoValid(info) ? info : null;
    }

    private MP3Info getMP3InfoFromInode(InodeHandle vfsInodeHandle) throws FileNotFoundException, KeyNotFoundException {
        return vfsInodeHandle.getPluginMetaData(MP3Info.MP3INFO);
    }

    private MP3Info fetchMP3InfoFromIndex(RemoteSlave rslave, String index) throws RemoteIOException, SlaveUnavailableException {
        return ((AsyncResponseMP3Info) rslave.fetchResponse(index)).getMP3Info();
    }

    private ZipscriptMP3Issuer getMP3Issuer() {
        return (ZipscriptMP3Issuer) GlobalContext.getGlobalContext().getSlaveManager().getProtocolCentral().getIssuerForClass(ZipscriptMP3Issuer.class);
    }
}
