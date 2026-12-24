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

import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.protocol.AbstractIssuer;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.srr.common.SrrProtocol;

/**
 * Master side of the SRR slave protocol.
 */
public class SrrIssuer extends AbstractIssuer {

    @Override
    public String getProtocolName() {
        return SrrProtocol.PROTOCOL_NAME;
    }

    public String issueRarHeaders(RemoteSlave rslave, String path) throws SlaveUnavailableException {
        String index = rslave.fetchIndex();
        rslave.sendCommand(new AsyncCommandArgument(index, SrrProtocol.CMD_RAR_HEADERS, path));
        return index;
    }

    public String issueSample(RemoteSlave rslave, String path, long maxBytes) throws SlaveUnavailableException {
        String index = rslave.fetchIndex();
        rslave.sendCommand(new AsyncCommandArgument(index, SrrProtocol.CMD_SAMPLE,
                new String[]{path, Long.toString(maxBytes)}));
        return index;
    }

    public String issueStoredFile(RemoteSlave rslave, String path, int maxBytes) throws SlaveUnavailableException {
        String index = rslave.fetchIndex();
        rslave.sendCommand(new AsyncCommandArgument(index, SrrProtocol.CMD_STORED_FILE,
                new String[]{path, Integer.toString(maxBytes)}));
        return index;
    }
}
