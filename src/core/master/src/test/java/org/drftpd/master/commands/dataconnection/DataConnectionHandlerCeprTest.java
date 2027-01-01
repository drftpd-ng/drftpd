/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.master.commands.dataconnection;

import org.drftpd.common.network.PassiveConnection;
import org.drftpd.common.util.BindAddressList;
import org.drftpd.common.util.PortRange;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.TransferState;
import org.drftpd.master.util.FtpRequest;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The CEPR command, and the address EPSV names for listings after it. File transfers are in
 * {@link DataConnectionHandlerSlaveListenTest}.
 */
public class DataConnectionHandlerCeprTest {

    private String _control = "2001:db8::1";
    private String _pasvAddr;
    private BindAddressList _dataIPs = BindAddressList.allInterfaces();
    private PassiveConnection _listener;
    private InetAddress _bindIP;
    private DataConnectionHandler _handler;
    private BaseFtpConnection _conn;

    @BeforeEach
    public void setUp() {
        _handler = new DataConnectionHandler() {
            @Override
            String masterPasvAddr() {
                return _pasvAddr;
            }

            @Override
            BindAddressList dataBindIPs() {
                return _dataIPs;
            }

            @Override
            PassiveConnection listenOnMaster(BaseFtpConnection conn, TransferState ts, InetAddress bindIP)
                    throws IOException {
                // the addresses of these tests don't exist here
                _bindIP = bindIP;
                _listener = new PassiveConnection(null, new PortRange(0), false, null);
                return _listener;
            }
        };
        Socket control = new Socket() {
            @Override
            public InetAddress getLocalAddress() {
                return InetAddress.ofLiteral(_control);
            }
        };
        _conn = new BaseFtpConnection() {
            @Override
            public Socket getControlSocket() {
                return control;
            }
        };
    }

    @AfterEach
    public void tearDown() {
        _conn.getTransferState().reset();
    }

    private CommandRequest request(String command, String argument) {
        return new CommandRequest(command, argument, new DirectoryHandle("/"), null, _conn, new Properties());
    }

    private CommandResponse cepr(String argument) {
        return _handler.doCEPR(request("CEPR", argument));
    }

    private CommandResponse epsvForListing(String argument) {
        _conn.getTransferState().setPreTransferRequest(new FtpRequest("LIST"));
        return _handler.doEPSV(request("EPSV", argument));
    }

    private void assertNames(String tuple, CommandResponse r) {
        assertEquals(229, r.getCode(), r.getMessage());
        assertEquals("Entering Extended Passive Mode (" + tuple + _listener.getLocalPort() + "|)", r.getMessage());
        assertTrue(_conn.getTransferState().isPasv());
    }

    @Test
    public void onOffAndState() {
        assertEquals("CEPR is OFF", cepr(null).getMessage());
        assertEquals(200, cepr("ON").getCode());
        assertTrue(_conn.getObjectBoolean(DataConnectionHandler.CEPR));
        assertEquals("CEPR is ON", cepr(" ").getMessage());
        assertEquals(200, cepr("on").getCode());
        assertEquals(501, cepr("MAYBE").getCode());
        assertEquals(501, cepr("OFF NOW").getCode());
        assertTrue(_conn.getObjectBoolean(DataConnectionHandler.CEPR), "a bad argument changes nothing");
        assertEquals(200, cepr("off").getCode());
        assertFalse(_conn.getObjectBoolean(DataConnectionHandler.CEPR));
    }

    @Test
    public void isIndependentOfEpsvAddress() {
        _conn.setObject(DataConnectionHandler.EPSV_ADDRESS, true);
        cepr("ON");
        cepr("OFF");
        assertTrue(_conn.getObjectBoolean(DataConnectionHandler.EPSV_ADDRESS));
    }

    @Test
    public void listingNamesTheAddressTheClientLoggedInOn() {
        cepr("ON");
        assertNames("|2|2001:db8::1|", epsvForListing(null));
        assertNull(_bindIP);
    }

    @Test
    public void listingNamesTheAddressThatListens() {
        cepr("ON");
        _dataIPs = BindAddressList.of("master.data.ip", InetAddress.ofLiteral("2001:db8::5"));
        assertNames("|2|2001:db8::5|", epsvForListing("2"));
        assertEquals(InetAddress.ofLiteral("2001:db8::5"), _bindIP);
    }

    @Test
    public void listingNamesPasvAddrOfTheSameProtocolOnly() {
        cepr("ON");
        _pasvAddr = "198.51.100.9";
        assertNames("|2|2001:db8::1|", epsvForListing(null));
        _control = "192.0.2.1";
        assertNames("|1|198.51.100.9|", epsvForListing(null));
        _control = "2001:db8::1";
        _pasvAddr = "2001:db8::9";
        assertNames("|2|2001:db8::9|", epsvForListing(null));
    }

    @Test
    public void listingUsesTheListenerAndNotAnEarlierEprt() {
        cepr("ON");
        _conn.getTransferState().setPortAddress(new InetSocketAddress(InetAddress.ofLiteral("2001:db8::7"), 5000));
        assertNames("|2|2001:db8::1|", epsvForListing(null));
        assertFalse(_conn.getTransferState().isPort());
    }

    @Test
    public void listingStaysOnTheControlConnectionsProtocol() {
        cepr("ON");
        CommandResponse r = epsvForListing("1");
        assertEquals(522, r.getCode());
        assertEquals("Network protocol not supported, use (2)", r.getMessage());
        assertNull(_listener);
    }

    @Test
    public void unresolvablePasvAddrIs500AndKeepsThePret() {
        cepr("ON");
        _pasvAddr = "nowhere.invalid";
        assertEquals(500, epsvForListing(null).getCode());
        assertNull(_listener);
        assertTrue(_conn.getTransferState().isPreTransfer());
    }

    @Test
    public void behindABouncerTheMastersOwnAddressIsNotShown() {
        cepr("ON");
        _conn.setObject(BaseFtpConnection.BOUNCERALLOWED, true);
        CommandResponse r = epsvForListing(null);
        assertEquals(500, r.getCode());
        assertFalse((r.getMessage() + r.getComment()).contains("2001:db8"), r.getMessage());
        assertNull(_listener);
        assertTrue(_conn.getTransferState().isPreTransfer());
        // with a pasv_addr for the client there is no problem
        _pasvAddr = "2001:db8::9";
        assertNames("|2|2001:db8::9|", epsvForListing(null));
        assertNotNull(_listener);
    }
}
