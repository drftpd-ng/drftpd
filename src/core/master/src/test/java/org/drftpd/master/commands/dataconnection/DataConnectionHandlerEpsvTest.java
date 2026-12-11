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
package org.drftpd.master.commands.dataconnection;

import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.TransferState;
import org.drftpd.master.util.FtpRequest;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * EPSV with and without the EPSV ADDRESS extension (docs/rfc/0007-epsv-address-extension.md), for the
 * parts that need no slave: the checks before a slave is picked, and the reply built from the address
 * the slave listens on.
 */
public class DataConnectionHandlerEpsvTest {

    private DataConnectionHandler _handler;
    private BaseFtpConnection _conn;

    @BeforeEach
    public void setUp() {
        _handler = new DataConnectionHandler();
        // a control connection to the master's IPv4 address
        Socket control = new Socket() {
            @Override
            public InetAddress getLocalAddress() {
                return InetAddress.ofLiteral("192.0.2.1");
            }
        };
        _conn = new BaseFtpConnection() {
            @Override
            public Socket getControlSocket() {
                return control;
            }
        };
    }

    private CommandResponse epsv(String argument) {
        return _handler.doEPSV(new CommandRequest("EPSV", argument, new DirectoryHandle("/"), null, _conn,
                new Properties()));
    }

    private void pret(String argument) {
        _conn.getTransferState().setPreTransferRequest(new FtpRequest(argument));
    }

    private void enableExtension() {
        _conn.setObject(DataConnectionHandler.EPSV_ADDRESS, true);
    }

    @Test
    public void withoutTheExtensionAFileTransferIsRefusedAndThePretKept() {
        pret("RETR file.bin");
        CommandResponse r = epsv(null);
        assertEquals(500, r.getCode());
        assertTrue(String.join("\n", r.getComment()).contains("OPTS EPSV ADDRESS ON"), r.getComment().toString());
        TransferState ts = _conn.getTransferState();
        assertTrue(ts.isPreTransfer(), "the PRET is kept for a fallback to EPRT/PORT/PASV");
    }

    @Test
    public void unknownProtocolIs522() {
        assertEquals("Network protocol not supported, use (1)", epsv("7").getMessage());
        enableExtension();
        CommandResponse r = epsv("7");
        assertEquals(522, r.getCode());
        assertEquals("Network protocol not supported, use (1,2)", r.getMessage());
    }

    @Test
    public void otherProtocolThanTheControlConnection() {
        // without the extension the data connection goes to the control connection's address
        assertEquals(522, epsv("2").getCode());
        // with it, EPSV 2 can be meant for a slave, so it gets as far as the PRET check
        enableExtension();
        CommandResponse r = epsv("2");
        assertEquals(500, r.getCode());
        assertTrue(r.getMessage().contains("PRET"), r.getMessage());
    }

    @Test
    public void listingsStayOnTheControlConnectionsProtocol() {
        enableExtension();
        pret("LIST");
        CommandResponse r = epsv("2");
        assertEquals(522, r.getCode());
        assertEquals("Network protocol not supported, use (1)", r.getMessage());
        assertTrue(_conn.getTransferState().isPreTransfer());
    }

    @Test
    public void epsvAllStillWorks() {
        assertEquals(200, epsv("ALL").getCode());
        assertTrue(_conn.getObjectBoolean(DataConnectionHandler.EPSV_ALL));
    }

    @Test
    public void slaveReplyNamesTheSlave() throws Exception {
        InetSocketAddress v6 = new InetSocketAddress(InetAddress.getByName("2001:db8::20"), 6446);
        CommandResponse r = DataConnectionHandler.epsvSlaveReply(v6, null, "slave1");
        assertEquals(229, r.getCode());
        assertEquals("Entering Extended Passive Mode (|2|2001:db8::20|6446|)", r.getMessage());
        assertEquals(229, DataConnectionHandler.epsvSlaveReply(v6, 2, "slave1").getCode());

        // an IPv4-only slave for an IPv6 client: net-prt 1
        InetSocketAddress v4 = new InetSocketAddress(InetAddress.getByName("192.0.2.30"), 7001);
        assertEquals("Entering Extended Passive Mode (|1|192.0.2.30|7001|)",
                DataConnectionHandler.epsvSlaveReply(v4, null, "slave2").getMessage());
    }

    @Test
    public void slaveReplyErrors() throws Exception {
        InetSocketAddress v4 = new InetSocketAddress(InetAddress.getByName("192.0.2.30"), 7001);
        CommandResponse r = DataConnectionHandler.epsvSlaveReply(v4, 2, "slave2");
        assertEquals(522, r.getCode());
        assertEquals("Network protocol not supported for this transfer, use (1)", r.getMessage());

        CommandResponse unresolved = DataConnectionHandler.epsvSlaveReply(
                InetSocketAddress.createUnresolved("nowhere.invalid", 7001), null, "slave3");
        assertEquals(425, unresolved.getCode());
        assertTrue(unresolved.getMessage().contains("slave3"), unresolved.getMessage());
    }
}
