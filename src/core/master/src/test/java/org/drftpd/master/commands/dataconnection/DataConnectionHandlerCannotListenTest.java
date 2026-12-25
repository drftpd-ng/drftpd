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

import org.drftpd.common.exceptions.RemoteIOException;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PASV when the selected slave has no free passive port: the slave stays online and another one is used.
 */
public class DataConnectionHandlerCannotListenTest {

    /** A connected slave that answers "listen" with a port, or with an IOException when it has none left. */
    private static class ListeningSlave extends RemoteSlave {
        private final boolean _hasPorts;
        private int _listens;
        private int _offline;

        ListeningSlave(String name, boolean hasPorts) {
            super(name);
            _hasPorts = hasPorts;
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
        public void setOffline(String reason, long generation) {
            _offline++;
        }

        @Override
        public String getPASVIP() {
            return "192.0.2.30";
        }

        @Override
        public String fetchIndex() {
            return "idx";
        }

        @Override
        public synchronized void sendCommand(AsyncCommandArgument rac) {
            _listens++;
        }

        @Override
        public ConnectInfo fetchTransferResponseFromIndex(String index, long generation) throws RemoteIOException {
            if (!_hasPorts) {
                throw new RemoteIOException(new IOException("PortRange exhausted"));
            }
            TransferIndex ti = new TransferIndex(1);
            return new ConnectInfo(7001, ti, new TransferStatus(0, 0, 0, false, ti));
        }

        @Override
        public RemoteTransfer getTransfer(TransferIndex ti) {
            try {
                return new RemoteTransfer(new ConnectInfo(7001, ti, new TransferStatus(0, 0, 0, false, ti)), this);
            } catch (SlaveUnavailableException e) {
                throw new AssertionError(e);
            }
        }
    }

    private static class TestConnection extends BaseFtpConnection {
        private final User _user = new DummyUser("user1");

        void setRequest(FtpRequest request) {
            _request = request;
        }

        @Override
        public Socket getControlSocket() {
            return new Socket() {
                @Override
                public InetAddress getLocalAddress() {
                    return InetAddress.getLoopbackAddress();
                }

                @Override
                public InetAddress getInetAddress() {
                    return InetAddress.getLoopbackAddress();
                }
            };
        }

        @Override
        public User getUserNull(String name) {
            return _user;
        }

        @Override
        public DirectoryHandle getCurrentDirectory() {
            return new DirectoryHandle("/") {
                @Override
                public FileHandle getFile(String name, User u) throws java.io.FileNotFoundException {
                    if (name.equals("file.bin")) {
                        return new FileHandle("/file.bin");
                    }
                    throw new java.io.FileNotFoundException(name);
                }
            };
        }
    }

    private static Field issuer() throws NoSuchFieldException {
        Field f = SlaveManager.class.getDeclaredField("_basicIssuer");
        f.setAccessible(true);
        return f;
    }

    private Object _previousIssuer;
    private final DataConnectionHandler _handler = new DataConnectionHandler();
    private final TestConnection _conn = new TestConnection();
    private final List<ListeningSlave> _slaves = new ArrayList<>();

    @BeforeEach
    public void setUp() throws Exception {
        _previousIssuer = issuer().get(null);
        issuer().set(null, new BasicIssuer());
        new DummyGlobalContext().setSlaveSelectionManager(new SlaveSelectionManagerInterface() {
            @Override
            public void reload() {
            }

            @Override
            public RemoteSlave getASlave(BaseFtpConnection conn, char direction, InodeHandle file)
                    throws NoAvailableSlaveException {
                return getASlave(conn, direction, file, List.of());
            }

            @Override
            public RemoteSlave getASlave(BaseFtpConnection conn, char direction, InodeHandle file,
                                         Collection<RemoteSlave> excluded) throws NoAvailableSlaveException {
                return _slaves.stream().filter(s -> !excluded.contains(s)).findFirst()
                        .orElseThrow(NoAvailableSlaveException::new);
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
    }

    @AfterEach
    public void tearDown() throws Exception {
        issuer().set(null, _previousIssuer);
    }

    private CommandResponse send(String command, String argument) {
        CommandRequest request = new CommandRequest(command, argument, _conn.getCurrentDirectory(), "user1",
                _conn, new Properties());
        _conn.setRequest(new FtpRequest(argument == null ? command : command + " " + argument));
        return switch (command) {
            case "PRET" -> _handler.doPRET(request);
            case "EPSV" -> _handler.doEPSV(request);
            default -> _handler.doPASVandCPSV(request);
        };
    }

    @Test
    public void theNextSlaveIsUsedAndTheFirstStaysOnlineForADownload() {
        theNextSlaveIsUsedAndTheFirstStaysOnline("RETR file.bin");
    }

    @Test
    public void theNextSlaveIsUsedAndTheFirstStaysOnlineForAnUpload() {
        theNextSlaveIsUsedAndTheFirstStaysOnline("STOR new.bin");
    }

    private void theNextSlaveIsUsedAndTheFirstStaysOnline(String pret) {
        ListeningSlave full = new ListeningSlave("full", false);
        ListeningSlave free = new ListeningSlave("free", true);
        _slaves.addAll(List.of(full, free));
        assertEquals(200, send("PRET", pret).getCode());
        assertEquals(227, send("PASV", null).getCode());
        assertSame(free, _conn.getTransferState().getTransferSlave());
        assertEquals(1, full._listens);
        assertEquals(0, full._offline);
    }

    @Test
    public void everySlaveIsAskedOnceThenPasvIsRefusedForADownload() {
        everySlaveIsAskedOnceThenPasvIsRefused("RETR file.bin");
    }

    @Test
    public void everySlaveIsAskedOnceThenPasvIsRefusedForAnUpload() {
        everySlaveIsAskedOnceThenPasvIsRefused("STOR new.bin");
    }

    private void everySlaveIsAskedOnceThenPasvIsRefused(String pret) {
        _slaves.addAll(List.of(new ListeningSlave("full1", false), new ListeningSlave("full2", false)));
        assertEquals(200, send("PRET", pret).getCode());
        assertEquals(450, send("PASV", null).getCode());
        for (ListeningSlave s : _slaves) {
            assertEquals(1, s._listens, s.getName());
            assertEquals(0, s._offline, s.getName());
        }
    }

    @Test
    public void epsvUsesTheNextSlaveAndTheFirstStaysOnline() {
        ListeningSlave refuses = new ListeningSlave("refuses", false);
        ListeningSlave free = new ListeningSlave("free", true);
        _slaves.addAll(List.of(refuses, free));
        _conn.setObject(DataConnectionHandler.EPSV_ADDRESS, true);
        assertEquals(200, send("PRET", "RETR file.bin").getCode());
        assertEquals(229, send("EPSV", null).getCode());
        assertSame(free, _conn.getTransferState().getTransferSlave());
        assertEquals(1, refuses._listens);
        assertEquals(0, refuses._offline);
    }

    @Test
    public void epsvRefusedByEverySlaveIs425AndKeepsThePret() {
        ListeningSlave refuses = new ListeningSlave("refuses", false);
        _slaves.add(refuses);
        _conn.setObject(DataConnectionHandler.EPSV_ADDRESS, true);
        assertEquals(200, send("PRET", "RETR file.bin").getCode());
        assertEquals(425, send("EPSV", null).getCode());
        assertEquals(1, refuses._listens);
        assertEquals(0, refuses._offline);
        assertTrue(_conn.getTransferState().isPreTransfer());
        assertNull(_conn.getTransferState().getTransferSlave());
    }
}
