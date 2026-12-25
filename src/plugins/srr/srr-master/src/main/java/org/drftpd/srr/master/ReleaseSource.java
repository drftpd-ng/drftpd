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
package org.drftpd.srr.master;

import org.drftpd.srr.common.RarVolumeHeaders;
import org.drftpd.srr.common.SampleResult;

import java.io.IOException;
import java.util.Map;

/**
 * What {@link SrrBuilder} needs from a release directory: its files and the slaves holding them.
 */
public interface ReleaseSource {

    /** @return VFS path of the release directory, for log lines */
    String getPath();

    boolean isNuked();

    /** @return file names directly in the release directory, with their sizes */
    Map<String, Long> getFiles() throws IOException;

    /**
     * @throws SlaveOfflineException when no slave holding the file is online
     * @throws IOException           when the slave refused or failed
     */
    byte[] fetchStoredFile(String name, int maxBytes) throws IOException;

    /**
     * @throws SlaveOfflineException when no slave holding the volume is online
     * @throws IOException           when the slave refused or failed (corrupt volume, size limit)
     */
    RarVolumeHeaders fetchRarHeaders(String name) throws IOException;

    /** @return files of the "Sample" subdirectory with their sizes, by path from the release ("Sample/x.mkv") */
    Map<String, Long> getSampleFiles() throws IOException;

    /**
     * @param path one of {@link #getSampleFiles()}
     * @throws SlaveOfflineException when no slave holding the sample is online, it did not answer in time, or the
     *                               sample is still being uploaded
     * @throws org.drftpd.master.exceptions.UnsupportedSlaveCommandException when the slaves holding the sample are
     *                               too old to read samples
     * @throws IOException           when the slave refused or failed
     */
    SampleResult fetchSample(String path, long maxBytes) throws IOException;
}
