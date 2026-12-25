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
package org.drftpd.master.protocol;

import org.drftpd.common.exceptions.SSLUnavailableException;
import org.drftpd.common.protocol.AbstractIssuer;
import org.drftpd.common.slave.TransferIndex;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.slavemanagement.RemoteSlave;

import java.net.InetAddress;

/**
 * In order to Master be able to scope the BasicIssuer, this abstract class was need so
 * we could instead of referecing everything to the BasicIssuer, which is out of master's scope,
 * we are referencing to this AbstractBasicIssuer which is, later on, mapped to a BasicIssuer instance.
 *
 * @author fr0w
 * @version $Id$
 */
public abstract class AbstractBasicIssuer extends AbstractIssuer {
    public abstract String issueChecksumToSlave(RemoteSlave rslave, String path) throws SlaveUnavailableException;

    public abstract String issueConnectToSlave(RemoteSlave rslave, String ip, int port,
                                               boolean encryptedDataChannel, boolean useSSLClientHandshake) throws SlaveUnavailableException, SSLUnavailableException;

    public abstract String issueDeleteToSlave(RemoteSlave rslave, String sourceFile) throws SlaveUnavailableException;

    /**
     * Asks a slave to listen for a data connection.
     *
     * @param announced the address the other side will be told to connect to: the slave listens on an address of its
     *                  family, or answers with an IOException when it has none. Null when it is unknown (it doesn't
     *                  resolve); the slave then listens on its first address
     * @return String index, needs to be used to fetch the response
     */
    public abstract String issueListenToSlave(RemoteSlave rslave, boolean isSecureTransfer, boolean useSSLClientMode,
                                              InetAddress announced) throws SlaveUnavailableException, SSLUnavailableException;

    public abstract String issueMaxPathToSlave(RemoteSlave rslave) throws SlaveUnavailableException;

    public abstract String issuePingToSlave(RemoteSlave rslave) throws SlaveUnavailableException;

    public abstract String issueReceiveToSlave(RemoteSlave rslave, String name, char c, long position,
                                               String inetAddress, TransferIndex tindex, long minSpeed, long maxSpeed,
                                               long graceMillis) throws SlaveUnavailableException;

    public abstract String issueRenameToSlave(RemoteSlave rslave, String from, String toDirPath,
                                              String toName) throws SlaveUnavailableException;

    public abstract String issueStatusToSlave(RemoteSlave rslave) throws SlaveUnavailableException;

    public abstract void issueAbortToSlave(RemoteSlave rslave, TransferIndex transferIndex, String reason)
            throws SlaveUnavailableException;


    public abstract String issueSendToSlave(RemoteSlave rslave, String name, char c, long position,
                                            String inetAddress, TransferIndex tindex, long minSpeed, long maxSpeed,
                                               long graceMillis) throws SlaveUnavailableException;

    public abstract String issueRemergeToSlave(RemoteSlave rslave, String path, boolean partialRemerge,
                                               long skipAgeCutoff, long masterTime, boolean instantOnline) throws SlaveUnavailableException;

    public abstract void issueRemergePauseToSlave(RemoteSlave rslave) throws SlaveUnavailableException;

    public abstract void issueRemergeResumeToSlave(RemoteSlave rslave) throws SlaveUnavailableException;

    public abstract String issueCheckSSL(RemoteSlave rslave) throws SlaveUnavailableException;

    public abstract String issueSysInfoToSlave(RemoteSlave rslave) throws SlaveUnavailableException;
}
