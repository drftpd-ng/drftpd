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
package org.drftpd.zipscript.master.sfv;

import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.protocol.AbstractIssuer;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.zipscript.common.sfv.SFVInfo;

/**
 * @author fr0w
 * @version $Id$
 */
public class ZipscriptIssuer extends AbstractIssuer {
    @Override
    public String getProtocolName() {
        return "ZipscriptProtocol";
    }

    /**
     * Asks the slave to create an SFV file, the response is the {@code SFVInfo} of the new file.
     */
    public String issueWriteSFVToSlave(RemoteSlave rslave, String path, String content) throws SlaveUnavailableException {
        String index = rslave.fetchIndex();
        AsyncCommandArgument ac = new AsyncCommandArgument(index, "writeSfv", new String[]{path, content});
        rslave.sendCommand(ac);

        return index;
    }

    /**
     * Like {@link #issueSFVFileToSlave}, but the slave answers with an IOException whose message starts with
     * {@link SFVInfo#STRICT_FAILED} if the SFV fails the strict check. An older slave does not check.
     */
    public String issueStrictSFVFileToSlave(RemoteSlave rslave, String path) throws SlaveUnavailableException {
        String index = rslave.fetchIndex();
        AsyncCommandArgument ac = new AsyncCommandArgument(index, "sfvFile", new String[]{path, SFVInfo.STRICT});
        rslave.sendCommand(ac);

        return index;
    }

    public String issueSFVFileToSlave(RemoteSlave rslave, String path) throws SlaveUnavailableException {
        String index = rslave.fetchIndex();
        AsyncCommandArgument ac = new AsyncCommandArgument(index, "sfvFile", path);
        rslave.sendCommand(ac);

        return index;
    }

    /**
     * Asks the slave to create any small text file. This is the "writeSfv" command, which writes whatever content
     * it is given: a command of its own would set every slave that doesn't know it offline. The response is an
     * {@code SFVInfo} of which only the checksum means something.
     */
    public String issueWriteFileToSlave(RemoteSlave rslave, String path, String content) throws SlaveUnavailableException {
        return issueWriteSFVToSlave(rslave, path, content);
    }
}
