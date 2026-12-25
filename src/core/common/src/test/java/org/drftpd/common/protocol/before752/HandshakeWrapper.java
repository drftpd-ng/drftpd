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
package org.drftpd.common.protocol.before752;

import java.io.Serializable;

/**
 * The fields of HandshakeWrapper in a master from before the data addresses were added. The simple name of the class
 * must stay HandshakeWrapper: ObjectInputStream compares it with the name in the stream.
 */
public class HandshakeWrapper implements Serializable {
    private static final long serialVersionUID = 1132945343705718899L;

    public boolean _status;
    public Exception _exception;
    public String _drftpdVersion;
    public String _drftpdCommit;
    public String _javaVersion;
}
