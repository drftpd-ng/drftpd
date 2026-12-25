/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */
package org.drftpd.jobs.master;

import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.slave.ConnectInfo;
import org.drftpd.master.protocol.BasicIssuer;
import org.drftpd.master.slavemanagement.DummyRemoteSlave;
import org.drftpd.master.slavemanagement.SlaveManager;
import org.drftpd.master.vfs.FileHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A slave2slave transfer asks the destination to listen in the family of the address that the source connects to, and
 * a refusal fails the transfer without setting the destination offline.
 */
public class SlaveTransferListenTest {

    /** A destination slave that refuses every listen. */
    private static class DestSlave extends DummyRemoteSlave {
        final List<String> _sent = new ArrayList<>();
        final String _pasvAddr;
        int _offline;

        DestSlave(String pasvAddr) {
            super("dest");
            _pasvAddr = pasvAddr;
        }

        @Override
        public String getPASVIP() {
            return _pasvAddr;
        }

        @Override
        public String fetchIndex() {
            return "00";
        }

        @Override
        public void sendCommand(AsyncCommandArgument rac) {
            _sent.add(rac.getName() + " " + rac.getArgs());
        }

        @Override
        public ConnectInfo fetchTransferResponseFromIndex(String index) throws RemoteIOException {
            throw new RemoteIOException(new IOException("No local address"));
        }

        @Override
        public void setOffline(String reason, long generation) {
            _offline++;
        }
    }

    private Object _previousIssuer;

    private static Field issuerField() throws NoSuchFieldException {
        Field f = SlaveManager.class.getDeclaredField("_basicIssuer");
        f.setAccessible(true);
        return f;
    }

    @BeforeEach
    public void setUp() throws Exception {
        _previousIssuer = issuerField().get(null);
        issuerField().set(null, new BasicIssuer());
    }

    @AfterEach
    public void tearDown() throws Exception {
        issuerField().set(null, _previousIssuer);
    }

    private void refusedListen(String pasvAddr, String sent) {
        DestSlave dest = new DestSlave(pasvAddr);
        SlaveTransfer transfer = new SlaveTransfer(new FileHandle("/test/file"), new DummyRemoteSlave("src"), dest,
                false);
        assertThrows(DestinationSlaveException.class, transfer::transfer);
        assertEquals(List.of(sent), dest._sent);
        assertEquals(0, dest._offline);
    }

    @Test
    public void theDestinationListensInTheFamilyOfItsAddress() {
        refusedListen("192.0.2.30", "listen false:false:1");
        refusedListen("2001:db8::20", "listen false:false:2");
    }
}
