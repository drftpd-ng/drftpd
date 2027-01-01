/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 3
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.slave.exceptions;

/**
 * @author mog
 * @version $Id$
 */
public class NoSFVEntryException extends Exception {
    /**
     *
     */
    private static final long serialVersionUID = 8633152529110607274L;

    public NoSFVEntryException() {
        super();
    }

    public NoSFVEntryException(String message) {
        super(message);
    }

    public NoSFVEntryException(Throwable cause) {
        super(cause);
    }

    public NoSFVEntryException(String message, Throwable cause) {
        super(message, cause);
    }
}
