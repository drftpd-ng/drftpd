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
package org.drftpd.mediainfo.common;

import org.drftpd.common.network.AsyncResponse;

/**
 * Tells the master whether MediaInfo works on the slave. Only sent when the master asks for it, so an older master
 * never gets this class.
 */
public class AsyncResponseMediaInfoStatus extends AsyncResponse {
    private static final long serialVersionUID = 1L;

    private final String _version;
    private final String _problem;

    /**
     * @param version the version of MediaInfo, empty when it is not known
     * @param problem why MediaInfo does not work, null when it does
     */
    public AsyncResponseMediaInfoStatus(String index, String version, String problem) {
        super(index);
        _version = version;
        _problem = problem;
    }

    public String getVersion() {
        return _version;
    }

    public String getProblem() {
        return _problem;
    }

    public String toString() {
        return getClass().getName();
    }
}
