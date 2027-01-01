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
package org.drftpd.master.commands.dataconnection;

import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.slave.ConnectInfo;
import org.drftpd.common.slave.TransferIndex;
import org.drftpd.common.slave.TransferStatus;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.RemoteTransfer;
import org.drftpd.master.network.TransferState;
import org.drftpd.master.protocol.BasicIssuer;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.slavemanagement.SlaveManager;
import org.drftpd.master.slaveselection.SlaveSelectionManagerInterface;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.tests.DummyUser;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.util.FtpRequest;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.InodeHandle;
import org.drftpd.slave.network.Transfer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.FileNotFoundException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PASV, CPSV and EPSV after a real PRET (through doPRET), with a fake slave that answers the listen
 * request, so the slave path of DataConnectionHandler runs: the slave choice, the listen, the reply, and
 * what a refused EPSV leaves in the transfer state.
 */
public class DataConnectionHandlerSlaveListenTest {

    /** A connected slave that answers "listen" without a network, and records what it was sent. */
    private static class ListeningSlave extends RemoteSlave {
        final List<AsyncCommandArgument> _sent = new ArrayList<>();
        final Map<TransferIndex, RemoteTransfer> _transfers = new HashMap<>();
        final String _pasvAddr;
        final String _pasvAddr6;
        int _nextIndex = 1;

        ListeningSlave(String name, String pasvAddr) {
            this(name, pasvAddr, null);
        }

        ListeningSlave(String name, String pasvAddr, String pasvAddr6) {
            super(name);
            _pasvAddr = pasvAddr;
            _pasvAddr6 = pasvAddr6;
        }

        @Override
        public String getProperty(String name, String def) {
            return "pasv_addr6".equals(name) ? (_pasvAddr6 != null ? _pasvAddr6 : def) : super.getProperty(name, def);
        }

        @Override
        public void setProperty(String name, String value) {
        }

        @Override
        public void commit() {
        }

        @Override
        public boolean isOnline() {
            return true;
        }

        @Override
        public String getPASVIP() {
            return _pasvAddr;
        }

        @Override
        public String fetchIndex() {
            return "idx" + _sent.size();
        }

        @Override
        public synchronized void sendCommand(AsyncCommandArgument rac) {
            _sent.add(rac);
        }

        @Override
        public ConnectInfo fetchTransferResponseFromIndex(String index, long generation)
                throws SlaveUnavailableException {
            TransferIndex ti = new TransferIndex(_nextIndex);
            ConnectInfo ci = new ConnectInfo(7000 + _nextIndex, ti, new TransferStatus(0, 0, 0, false, ti));
            _nextIndex++;
            _transfers.put(ti, new RemoteTransfer(ci, this));
            return ci;
        }

        @Override
        public RemoteTransfer getTransfer(TransferIndex transferIndex) {
            return _transfers.get(transferIndex);
        }

        List<String> sent(String name) {
            List<String> args = new ArrayList<>();
            for (AsyncCommandArgument c : _sent) {
                if (c.getName().equals(name)) {
                    args.add(String.join(",", c.getArgsArray()));
                }
            }
            return args;
        }
    }

    /** The control connection, user and current directory of a logged-in client. */
    private static class TestConnection extends BaseFtpConnection {
        private final Socket _control;
        private final User _user;
        private final DirectoryHandle _dir;

        TestConnection(Socket control, User user, DirectoryHandle dir) {
            _control = control;
            _user = user;
            _dir = dir;
        }

        void setRequest(FtpRequest request) {
            _request = request;
        }

        @Override
        public Socket getControlSocket() {
            return _control;
        }

        @Override
        public User getUserNull(String name) {
            return _user;
        }

        @Override
        public DirectoryHandle getCurrentDirectory() {
            return _dir;
        }
    }

    private static Field field(Class<?> c, String name) throws NoSuchFieldException {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private Object _previousIssuer;
    private DataConnectionHandler _handler;
    private TestConnection _conn;
    private User _user;
    private DirectoryHandle _dir;
    private ListeningSlave _slave;
    /** null: getASlave throws NoAvailableSlaveException */
    private RemoteSlave _selected;
    private final List<Character> _directions = new ArrayList<>();

    @BeforeEach
    public void setUp() throws Exception {
        Field issuer = field(SlaveManager.class, "_basicIssuer");
        _previousIssuer = issuer.get(null);
        issuer.set(null, new BasicIssuer());

        DummyGlobalContext gctx = new DummyGlobalContext();
        gctx.setSlaveSelectionManager(new SlaveSelectionManagerInterface() {
            @Override
            public void reload() {
            }

            @Override
            public RemoteSlave getASlave(BaseFtpConnection conn, char direction, InodeHandle file)
                    throws NoAvailableSlaveException {
                _directions.add(direction);
                if (_selected == null) {
                    throw new NoAvailableSlaveException();
                }
                return _selected;
            }

            @Override
            public RemoteSlave getASlaveForJobDownload(FileHandle file, Collection<RemoteSlave> destinationSlaves) {
                throw new UnsupportedOperationException();
            }

            @Override
            public RemoteSlave getASlaveForJobUpload(FileHandle file, Collection<RemoteSlave> destinationSlaves,
                                                     RemoteSlave sourceSlave) {
                throw new UnsupportedOperationException();
            }
        });

        _slave = new ListeningSlave("slave1", "192.0.2.30");
        _selected = _slave;
        _handler = new DataConnectionHandler();

        // a control connection to the master's IPv4 address, and a directory holding only file.bin
        Socket control = new Socket() {
            @Override
            public InetAddress getLocalAddress() {
                return InetAddress.ofLiteral("192.0.2.1");
            }

            @Override
            public InetAddress getInetAddress() {
                return InetAddress.ofLiteral("198.51.100.7");
            }
        };
        _user = new DummyUser("user1");
        User user = _user;
        DirectoryHandle dir = new DirectoryHandle("/") {
            @Override
            public FileHandle getFile(String name, User u) throws FileNotFoundException {
                if (name.equals("file.bin")) {
                    return new FileHandle("/file.bin");
                }
                throw new FileNotFoundException(name);
            }
        };
        _dir = dir;
        _conn = new TestConnection(control, user, dir);
    }

    @AfterEach
    public void tearDown() throws Exception {
        field(SlaveManager.class, "_basicIssuer").set(null, _previousIssuer);
    }

    private CommandResponse send(String command, String argument) {
        CommandRequest request = new CommandRequest(command, argument, _conn.getCurrentDirectory(), "user1",
                _conn, new Properties());
        _conn.setRequest(new FtpRequest(argument == null ? command : command + " " + argument));
        return switch (command) {
            case "PRET" -> _handler.doPRET(request);
            case "PASV", "CPSV" -> _handler.doPASVandCPSV(request);
            case "EPSV" -> _handler.doEPSV(request);
            case "EPRT" -> _handler.doEPRT(request);
            case "PORT" -> _handler.doPORT(request);
            case "REST" -> _handler.doREST(request);
            default -> throw new IllegalArgumentException(command);
        };
    }

    private void assertCode(int code, CommandResponse r) {
        assertEquals(code, r.getCode(), r.getCode() + " " + r.getMessage() + " " + r.getComment());
    }

    private void enableExtension() {
        _conn.setObject(DataConnectionHandler.EPSV_ADDRESS, true);
    }

    @Test
    public void ceprNamesTheSlaveLikeEpsvAddress() {
        _selected = new ListeningSlave("slave6", "192.0.2.30", "2001:db8::20");
        _conn.setObject(DataConnectionHandler.CEPR, true);
        assertCode(200, send("PRET", "RETR file.bin"));
        CommandResponse r = send("EPSV", "2");
        assertCode(229, r);
        assertEquals("Entering Extended Passive Mode (|2|2001:db8::20|7001|)", r.getMessage());
        assertSame(_selected, ts().getTransferSlave());
        // no "1" or "2": the protocol of the control connection, here IPv4
        r = send("EPSV", null);
        assertCode(229, r);
        assertTrue(r.getMessage().contains("(|1|192.0.2.30|"), r.getMessage());
    }

    @Test
    public void afterCeprOffAFileTransferIsRefusedAgain() {
        _conn.setObject(DataConnectionHandler.CEPR, false);
        assertCode(200, send("PRET", "RETR file.bin"));
        CommandResponse r = send("EPSV", null);
        assertCode(500, r);
        assertTrue(r.getComment().toString().contains("CEPR ON"), r.getComment().toString());
        assertTrue(ts().isPreTransfer());
    }

    private TransferState ts() {
        return _conn.getTransferState();
    }

    // ---- characterization: PASV, CPSV and EPSV without the extension, unchanged by the fix ----

    @Test
    public void pasvAfterPretRetrListensOnTheSlave() {
        assertCode(200, send("PRET", "RETR file.bin"));
        CommandResponse r = send("PASV", null);
        assertCode(227, r);
        assertEquals("Entering Passive Mode (192,0,2,30,27,89).", r.getMessage());
        assertTrue(r.getComment().toString().contains("slave1"), r.getComment().toString());
        assertEquals(List.of("false:false:1"), _slave.sent("listen"));
        assertEquals(List.of(Transfer.TRANSFER_SENDING_DOWNLOAD), _directions);
        assertTrue(ts().isPasv());
        assertTrue(ts().isPASVDownload());
        assertSame(_slave, ts().getTransferSlave());
        assertEquals("/file.bin", ts().getTransferFile().getPath());
    }

    @Test
    public void pasvAfterPretStorListensOnTheSlave() {
        assertCode(200, send("PRET", "STOR new.bin"));
        assertCode(227, send("PASV", null));
        assertEquals(List.of(Transfer.TRANSFER_RECEIVING_UPLOAD), _directions);
        assertTrue(ts().isPASVUpload());
        assertSame(_slave, ts().getTransferSlave());
    }

    @Test
    public void cpsvAsksTheSlaveForClientModeAndClearsIt() {
        assertCode(200, send("PRET", "RETR file.bin"));
        assertCode(227, send("CPSV", null));
        assertEquals(List.of("false:true:1"), _slave.sent("listen"));
        assertFalse(ts().getSSLHandshakeClientMode());
    }

    @Test
    public void pasvWithoutASlaveIs450AndResets() {
        _selected = null;
        assertCode(200, send("PRET", "RETR file.bin"));
        assertCode(350, send("REST", "100"));
        assertCode(450, send("PASV", null));
        assertFalse(ts().isPreTransfer());
        assertFalse(ts().isPasv());
        assertEquals(0, ts().getResumePosition());
    }

    @Test
    public void pasvToAnIpv6SlaveIs500AndResets() {
        _selected = new ListeningSlave("slave6", "2001:db8::20");
        assertCode(200, send("PRET", "RETR file.bin"));
        CommandResponse r = send("PASV", null);
        assertCode(500, r);
        assertTrue(r.getMessage().contains("2001:db8::20"), r.getMessage());
        assertFalse(ts().isPreTransfer());
    }

    @Test
    public void epsvWithoutTheExtensionNeverReachesASlave() {
        assertCode(200, send("PRET", "RETR file.bin"));
        assertCode(350, send("REST", "100"));
        CommandResponse r = send("EPSV", null);
        assertCode(500, r);
        assertTrue(r.getComment().toString().contains("OPTS EPSV ADDRESS ON"), r.getComment().toString());
        assertTrue(_slave._sent.isEmpty());
        assertTrue(_directions.isEmpty());
        assertTrue(ts().isPreTransfer());
        assertFalse(ts().isPasv());
        assertEquals(100, ts().getResumePosition());
        // the fallback still works
        assertCode(200, send("EPRT", "|1|198.51.100.7|5000|"));
        assertTrue(ts().isPort());
        assertEquals(100, ts().getResumePosition());
    }

    @Test
    public void epsv2WithoutTheExtensionIs522() {
        assertCode(200, send("PRET", "RETR file.bin"));
        assertCode(522, send("EPSV", "2"));
        assertTrue(_slave._sent.isEmpty());
        assertTrue(ts().isPreTransfer());
    }

    // ---- with the extension: these fail before the fix ----

    @Test
    public void epsvAfterPretRetrNamesTheSlave() {
        enableExtension();
        assertCode(200, send("PRET", "RETR file.bin"));
        CommandResponse r = send("EPSV", null);
        assertCode(229, r);
        assertEquals("Entering Extended Passive Mode (|1|192.0.2.30|7001|)", r.getMessage());
        assertEquals(List.of("false:false:1"), _slave.sent("listen"));
        assertEquals(List.of(Transfer.TRANSFER_SENDING_DOWNLOAD), _directions);
        assertTrue(ts().isPASVDownload());
        assertSame(_slave, ts().getTransferSlave());
        assertEquals("/file.bin", ts().getTransferFile().getPath());
    }

    @Test
    public void epsvAfterPretStorNamesTheSlave() {
        enableExtension();
        assertCode(200, send("PRET", "STOR new.bin"));
        CommandResponse r = send("EPSV", "1");
        assertCode(229, r);
        assertEquals("Entering Extended Passive Mode (|1|192.0.2.30|7001|)", r.getMessage());
        assertEquals(List.of(Transfer.TRANSFER_RECEIVING_UPLOAD), _directions);
        assertTrue(ts().isPASVUpload());
    }

    @Test
    public void epsvToAnIpv6SlaveNamesIt() {
        enableExtension();
        _selected = new ListeningSlave("slave6", "2001:db8::20");
        assertCode(200, send("PRET", "RETR file.bin"));
        CommandResponse r = send("EPSV", "2");
        assertCode(229, r);
        assertEquals("Entering Extended Passive Mode (|2|2001:db8::20|7001|)", r.getMessage());
    }

    @Test
    public void wrongFamilyIsRefusedBeforeTheSlaveListensAndKeepsRestAndPort() {
        enableExtension();
        assertCode(200, send("PRET", "RETR file.bin"));
        assertCode(350, send("REST", "1048576"));
        assertCode(200, send("EPRT", "|1|198.51.100.7|5000|"));
        CommandResponse r = send("EPSV", "2");
        assertCode(522, r);
        assertEquals("Network protocol not supported for this transfer, use (1)", r.getMessage());
        // checked before the slave was asked to listen, so there's nothing to abort
        assertEquals(List.of(), _slave.sent("listen"));
        assertEquals(List.of(), _slave.sent("abort"));
        assertTrue(ts().isPreTransfer());
        assertEquals("/file.bin", ts().getTransferFile().getPath());
        assertEquals(1048576, ts().getResumePosition());
        assertTrue(ts().isPort(), "the EPRT address given before the refused EPSV is kept");
        assertFalse(ts().isPasv());
        assertNull(ts().getTransferSlave());
    }

    @Test
    public void refusedEpsvThenEprtKeepsTheResumePosition() {
        enableExtension();
        assertCode(200, send("PRET", "RETR file.bin"));
        assertCode(350, send("REST", "1048576"));
        assertCode(522, send("EPSV", "2"));
        assertCode(200, send("EPRT", "|1|198.51.100.7|5000|"));
        assertTrue(ts().isPort());
        assertFalse(ts().isPasv());
        assertTrue(ts().isPreTransfer());
        assertEquals(1048576, ts().getResumePosition());
    }

    @Test
    public void epsvWithoutASlaveIs425AndKeepsTheState() {
        enableExtension();
        _selected = null;
        assertCode(200, send("PRET", "RETR file.bin"));
        assertCode(350, send("REST", "100"));
        assertCode(200, send("PORT", "198,51,100,7,19,136"));
        assertCode(425, send("EPSV", null));
        assertTrue(ts().isPreTransfer());
        assertEquals("/file.bin", ts().getTransferFile().getPath());
        assertEquals(100, ts().getResumePosition());
        assertTrue(ts().isPort());
        assertFalse(ts().isPasv());
    }

    // ---- two passive addresses per slave: pasv_addr + pasv_addr6 (RFC 0007, open question 4) ----

    /** Replaces the control connection by one to the master's IPv6 address, from an IPv6 client. */
    private void ipv6Control() {
        Socket control = new Socket() {
            @Override
            public InetAddress getLocalAddress() {
                return InetAddress.ofLiteral("2001:db8::1");
            }

            @Override
            public InetAddress getInetAddress() {
                return InetAddress.ofLiteral("2001:db8::7");
            }
        };
        _conn = new TestConnection(control, _user, _dir);
    }

    private ListeningSlave dualSlave() {
        ListeningSlave dual = new ListeningSlave("dual", "192.0.2.30", "2001:db8::20");
        _selected = dual;
        return dual;
    }

    @Test
    public void pasvUsesTheIpv4AddressOfADualSlave() {
        dualSlave();
        assertCode(200, send("PRET", "RETR file.bin"));
        CommandResponse r = send("PASV", null);
        assertCode(227, r);
        assertEquals("Entering Passive Mode (192,0,2,30,27,89).", r.getMessage());
    }

    @Test
    public void epsvFromIpv4ClientUsesTheIpv4Address() {
        enableExtension();
        dualSlave();
        assertCode(200, send("PRET", "RETR file.bin"));
        CommandResponse r = send("EPSV", null);
        assertCode(229, r);
        assertEquals("Entering Extended Passive Mode (|1|192.0.2.30|7001|)", r.getMessage());
    }

    @Test
    public void epsvFromIpv6ClientUsesTheIpv6Address() {
        ipv6Control();
        enableExtension();
        dualSlave();
        assertCode(200, send("PRET", "RETR file.bin"));
        CommandResponse r = send("EPSV", null);
        assertCode(229, r);
        assertEquals("Entering Extended Passive Mode (|2|2001:db8::20|7001|)", r.getMessage());
    }

    @Test
    public void explicitEpsvProtocolPicksThatAddress() {
        enableExtension();
        ListeningSlave dual = dualSlave();
        assertCode(200, send("PRET", "RETR file.bin"));
        assertEquals("Entering Extended Passive Mode (|2|2001:db8::20|7001|)", send("EPSV", "2").getMessage());
        assertEquals("Entering Extended Passive Mode (|1|192.0.2.30|7002|)", send("EPSV", "1").getMessage());
        // the second EPSV aborted the first listen
        assertEquals(1, dual.sent("abort").size(), dual._sent.toString());
    }

    @Test
    public void ipv6ClientAndIpv4OnlySlaveStillGetsTheIpv4Address() {
        // characterization: without pasv_addr6 nothing changes for an IPv6 client
        ipv6Control();
        enableExtension();
        assertCode(200, send("PRET", "RETR file.bin"));
        CommandResponse r = send("EPSV", null);
        assertCode(229, r);
        assertEquals("Entering Extended Passive Mode (|1|192.0.2.30|7001|)", r.getMessage());
    }

    // ---- the family sent with listen is the one of the announced address (RFC 0008 phase 3) ----

    private List<String> listenAfter(ListeningSlave slave, String command, String argument) {
        _selected = slave;
        assertCode(200, send("PRET", "RETR file.bin"));
        send(command, argument);
        return slave.sent("listen");
    }

    @Test
    public void listenGetsTheFamilyOfTheAnnouncedAddressNotOfTheClient() {
        ipv6Control();
        enableExtension();
        assertEquals(List.of("false:false:2"), listenAfter(dualSlave(), "EPSV", null));
        assertEquals(List.of("false:false:1"), listenAfter(dualSlave(), "EPSV", "1"));
        // PASV can only name an IPv4 address, whatever the client's family (or its bouncer's)
        assertEquals(List.of("false:false:1"), listenAfter(dualSlave(), "PASV", null));
        assertEquals(List.of("false:true:1"), listenAfter(dualSlave(), "CPSV", null));
        // an IPv6 client sent to the IPv4 address of a slave that has no other
        assertEquals(List.of("false:false:1"),
                listenAfter(new ListeningSlave("only4", "192.0.2.30"), "EPSV", null));
    }

    @Test
    public void explicitEpsv2FromAnIpv4ClientListensOnIpv6() {
        enableExtension();
        assertEquals(List.of("false:false:2"), listenAfter(dualSlave(), "EPSV", "2"));
    }

    @Test
    public void ipv4MappedPasvAddrListensOnIpv4() {
        assertEquals(List.of("false:false:1"),
                listenAfter(new ListeningSlave("mapped", "::ffff:192.0.2.30"), "PASV", null));
    }

    @Test
    public void addressThatDoesNotResolveSendsNoFamily() {
        // an invalid literal: refused by the JDK without a DNS lookup
        assertEquals(List.of("false:false"), listenAfter(new ListeningSlave("noname", "[bad"), "PASV", null));
    }

    @Test
    public void pasvAddr6ThatIsNotIpv6IsIgnoredAndEpsv2Refused() {
        enableExtension();
        ListeningSlave bad = new ListeningSlave("bad6", "192.0.2.30", "192.0.2.99");
        _selected = bad;
        assertCode(200, send("PRET", "RETR file.bin"));
        CommandResponse r = send("EPSV", "2");
        assertCode(522, r);
        assertEquals("Network protocol not supported for this transfer, use (1)", r.getMessage());
        assertEquals(List.of(), bad.sent("listen"));
        assertTrue(ts().isPreTransfer());
    }

    @Test
    public void cpsvUsesTheIpv4AddressOfADualSlave() {
        dualSlave();
        assertCode(200, send("PRET", "STOR new.bin"));
        CommandResponse r = send("CPSV", null);
        assertCode(227, r);
        assertEquals("Entering Passive Mode (192,0,2,30,27,89).", r.getMessage());
    }

    @Test
    public void ipv6OnlySlaveWithPasvAddr6StillRefusesPasv() {
        // characterization: an IPv6 pasv_addr gives PASV the existing 500, pasv_addr6 doesn't change that
        ListeningSlave only6 = new ListeningSlave("only6", "2001:db8::1", "2001:db8::20");
        _selected = only6;
        assertCode(200, send("PRET", "RETR file.bin"));
        assertCode(500, send("PASV", null));
    }

    // ---- reply codes of the EPSV ADDRESS draft, section 4.8 (PASV keeps its own codes) ----

    @Test
    public void epsvWithoutPretIs503AndPasvStays500() {
        enableExtension();
        CommandResponse r = send("EPSV", null);
        assertCode(503, r);
        assertTrue(r.getMessage().contains("PRET"), r.getMessage());
        assertCode(500, send("PASV", null));
    }

    @Test
    public void epsvToASlaveWithoutSslIs425AndKeepsThePret() {
        enableExtension();
        assertCode(200, send("PRET", "RETR file.bin"));
        assertCode(350, send("REST", "100"));
        ts().setSendFilesEncrypted(true);
        CommandResponse r = send("EPSV", null);
        assertCode(425, r);
        assertTrue(r.getMessage().contains("slave1"), r.getMessage());
        assertEquals(List.of(), _slave.sent("listen"));
        assertTrue(ts().isPreTransfer());
        assertEquals(100, ts().getResumePosition());
        assertFalse(ts().isPasv());
        assertNull(ts().getTransferSlave());
    }

    @Test
    public void pasvToASlaveWithoutSslStays421() {
        assertCode(200, send("PRET", "RETR file.bin"));
        ts().setSendFilesEncrypted(true);
        assertCode(421, send("PASV", null));
        assertEquals(List.of(), _slave.sent("listen"));
    }

    @Test
    public void epsvAfterARefusedPretOfAnotherCommandIs503() {
        enableExtension();
        assertCode(504, send("PRET", "DELE file.bin"));
        CommandResponse r = send("EPSV", null);
        assertCode(503, r);
        assertTrue(r.getMessage().contains("PRET RETR"), r.getMessage());
        assertTrue(_directions.isEmpty());
        assertEquals(List.of(), _slave.sent("listen"));
    }

    @Test
    public void pasvAfterARefusedPretOfAnotherCommandStays502() {
        assertCode(504, send("PRET", "DELE file.bin"));
        assertCode(502, send("PASV", null));
        assertTrue(_directions.isEmpty());
    }

    @Test
    public void unresolvablePasvAddrIsRefusedBeforeTheListen() {
        enableExtension();
        ListeningSlave x = new ListeningSlave("slaveX", "nowhere.invalid");
        _selected = x;
        assertCode(200, send("PRET", "RETR file.bin"));
        assertCode(350, send("REST", "100"));
        CommandResponse r = send("EPSV", null);
        assertCode(425, r);
        assertTrue(r.getMessage().contains("slaveX"), r.getMessage());
        assertEquals(List.of(), x.sent("listen"));
        assertTrue(ts().isPreTransfer());
        assertEquals(100, ts().getResumePosition());
        assertFalse(ts().isPasv());
        assertNull(ts().getTransferSlave());
    }

    @Test
    public void refusedEpsvAbortsAnEarlierListen() {
        // PASV made the slave listen, then a refused EPSV: that listen won't be used, so it's aborted
        enableExtension();
        assertCode(200, send("PRET", "RETR file.bin"));
        assertCode(227, send("PASV", null));
        assertCode(522, send("EPSV", "2"));
        assertEquals(1, _slave.sent("listen").size());
        assertEquals(List.of("1,reset"), _slave.sent("abort"));
        assertFalse(ts().isPasv());
        assertNull(ts().getTransferSlave());
        assertTrue(ts().isPreTransfer());
    }

    @Test
    public void secondEpsvAbortsTheFirstListen() {
        enableExtension();
        assertCode(200, send("PRET", "RETR file.bin"));
        assertEquals("Entering Extended Passive Mode (|1|192.0.2.30|7001|)", send("EPSV", null).getMessage());
        assertEquals("Entering Extended Passive Mode (|1|192.0.2.30|7002|)", send("EPSV", null).getMessage());
        assertEquals(2, _slave.sent("listen").size());
        assertEquals(List.of("1,reset"), _slave.sent("abort"));
        assertEquals(7002, ts().getAddress().getPort());
    }

    @Test
    public void secondPasvAbortsTheFirstListen() {
        assertCode(200, send("PRET", "RETR file.bin"));
        assertCode(227, send("PASV", null));
        assertCode(227, send("PASV", null));
        assertEquals(2, _slave.sent("listen").size());
        assertEquals(List.of("1,reset"), _slave.sent("abort"));
    }

    @Test
    public void epsvAfterEprtReplacesTheActiveAddress() {
        // the last data connection command wins, so RETR uses the slave's listen and doesn't make it
        // connect out while the listen stays open
        enableExtension();
        assertCode(200, send("PRET", "RETR file.bin"));
        assertCode(200, send("EPRT", "|1|198.51.100.7|5000|"));
        assertCode(229, send("EPSV", null));
        assertFalse(ts().isPort());
        assertTrue(ts().isPASVDownload());
    }

    // epsv_prefer_ipv6=1 in master.conf

    private void epsvPreferIpv6() {
        _handler = new DataConnectionHandler() {
            @Override
            boolean epsvPreferIpv6() {
                return true;
            }
        };
    }

    @Test
    public void epsvPreferIpv6GivesAnIpv4ClientTheIpv6Address() {
        epsvPreferIpv6();
        enableExtension();
        dualSlave();
        assertCode(200, send("PRET", "RETR file.bin"));
        CommandResponse r = send("EPSV", null);
        assertCode(229, r);
        assertEquals("Entering Extended Passive Mode (|2|2001:db8::20|7001|)", r.getMessage());
    }

    @Test
    public void epsvPreferIpv6FallsBackToIpv4WhenTheSlaveHasNoIpv6() {
        epsvPreferIpv6();
        enableExtension();
        assertCode(200, send("PRET", "RETR file.bin"));
        CommandResponse r = send("EPSV", null);
        assertCode(229, r);
        assertEquals("Entering Extended Passive Mode (|1|192.0.2.30|7001|)", r.getMessage());
    }

    @Test
    public void epsvPreferIpv6KeepsAnExplicitEpsv1() {
        epsvPreferIpv6();
        enableExtension();
        dualSlave();
        assertCode(200, send("PRET", "RETR file.bin"));
        assertEquals("Entering Extended Passive Mode (|1|192.0.2.30|7001|)", send("EPSV", "1").getMessage());
    }

    @Test
    public void epsvPreferIpv6LeavesPasvOnIpv4() {
        epsvPreferIpv6();
        dualSlave();
        assertCode(200, send("PRET", "RETR file.bin"));
        CommandResponse r = send("PASV", null);
        assertCode(227, r);
        assertEquals("Entering Passive Mode (192,0,2,30,27,89).", r.getMessage());
    }

    @Test
    public void epsvPreferIpv6WithoutTheExtensionStillRefusesEpsv() {
        epsvPreferIpv6();
        dualSlave();
        assertCode(200, send("PRET", "RETR file.bin"));
        assertCode(500, send("EPSV", null));
    }

    @Test
    public void parseEpsvPreferIpv6() {
        assertFalse(DataConnectionHandler.parseEpsvPreferIpv6(null));
        assertFalse(DataConnectionHandler.parseEpsvPreferIpv6(""));
        assertFalse(DataConnectionHandler.parseEpsvPreferIpv6("0"));
        assertFalse(DataConnectionHandler.parseEpsvPreferIpv6("false"));
        assertTrue(DataConnectionHandler.parseEpsvPreferIpv6("1"));
        assertTrue(DataConnectionHandler.parseEpsvPreferIpv6(" 1 "));
        assertTrue(DataConnectionHandler.parseEpsvPreferIpv6("TRUE"));
        // a typo keeps the old behaviour
        assertFalse(DataConnectionHandler.parseEpsvPreferIpv6("yes"));
        assertFalse(DataConnectionHandler.parseEpsvPreferIpv6("2"));
    }

    @Test
    public void epsvPreferIpv6AcceptsTrueAndFalse() {
        // documented as 1/0; true/false are accepted too, in any case
        assertTrue(DataConnectionHandler.parseEpsvPreferIpv6("true"));
        assertTrue(DataConnectionHandler.parseEpsvPreferIpv6("True"));
        assertFalse(DataConnectionHandler.parseEpsvPreferIpv6("FALSE"));
        assertFalse(DataConnectionHandler.epsvPreferIpv6((Properties) null));
        assertFalse(DataConnectionHandler.epsvPreferIpv6(new Properties()));
    }

    private static Properties masterConf(String epsvPreferIpv6) {
        Properties p = new Properties();
        p.setProperty(DataConnectionHandler.EPSV_PREFER_IPV6, epsvPreferIpv6);
        return p;
    }

    @Test
    public void siteReloadAppliesEpsvPreferIpv6WithoutRestart() {
        // SITE RELOAD replaces master.conf's Properties (ConfigManager.reload); the handler, built once
        // at startup, must see the new value on the next EPSV
        AtomicReference<Properties> loaded = new AtomicReference<>(masterConf("0"));
        _handler = new DataConnectionHandler() {
            @Override
            Properties masterConf() {
                return loaded.get();
            }
        };
        enableExtension();
        dualSlave();
        assertCode(200, send("PRET", "RETR file.bin"));
        assertTrue(send("EPSV", null).getMessage().startsWith("Entering Extended Passive Mode (|1|192.0.2.30|"));

        loaded.set(masterConf("1"));
        assertTrue(send("EPSV", null).getMessage().startsWith("Entering Extended Passive Mode (|2|2001:db8::20|"));

        loaded.set(masterConf("0"));
        assertTrue(send("EPSV", null).getMessage().startsWith("Entering Extended Passive Mode (|1|192.0.2.30|"));
    }
}
