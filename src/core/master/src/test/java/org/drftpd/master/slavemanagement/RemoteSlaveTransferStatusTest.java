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
package org.drftpd.master.slavemanagement;

import org.drftpd.common.slave.ConnectInfo;
import org.drftpd.common.slave.TransferIndex;
import org.drftpd.common.slave.TransferStatus;
import org.drftpd.master.network.RemoteTransfer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * How the reader thread hands a transfer status to its transfer. The first tests pin the behaviour from before;
 * the last one is the fix: a status for a transfer the master no longer knows used to throw in the reader thread,
 * which then dropped the slave.
 */
public class RemoteSlaveTransferStatusTest {

    /** A slave that is "online" without a socket. */
    private static class FakeSlave extends RemoteSlave {
        volatile boolean _online = true;
        volatile String _offlineReason;

        FakeSlave() {
            super("fake");
        }

        @Override
        public boolean isOnline() {
            return _online;
        }

        @Override
        public synchronized String getPASVIP() {
            return "127.0.0.1";
        }

        @Override
        public void commit() {
        }

        @Override
        public void setOffline(String reason) {
            _offlineReason = reason;
            _online = false;
        }

        @Override
        public void setOffline(String reason, long generation) {
            setOffline(reason);
        }
    }

    private FakeSlave _slave;

    @BeforeEach
    public void setUp() throws Exception {
        _slave = new FakeSlave();
        _slave.resetIndexes();
        Field transfers = RemoteSlave.class.getDeclaredField("_transfers");
        transfers.setAccessible(true);
        transfers.set(_slave, new ConcurrentHashMap<>());
    }

    private RemoteTransfer addTransfer(int index) throws Exception {
        TransferIndex ti = new TransferIndex(index);
        RemoteTransfer rt = new RemoteTransfer(
                new ConnectInfo(1234, ti, new TransferStatus(0, 0, 0, false, ti)), _slave);
        _slave.addTransfer(ti, rt);
        return rt;
    }

    @Test
    public void testRunningStatusUpdatesTheTransfer() throws Exception {
        RemoteTransfer rt = addTransfer(1);

        assertTrue(_slave.handleTransferStatus(new TransferStatus(10, 500, 0, false, new TransferIndex(1))));

        assertEquals(500, rt.getTransfered());
        assertSame(rt, _slave.getTransfer(new TransferIndex(1)));
        assertTrue(_slave.isOnline());
    }

    @Test
    public void testFinalStatusEndsTheTransfer() throws Exception {
        RemoteTransfer rt = addTransfer(2);

        assertTrue(_slave.handleTransferStatus(new TransferStatus(10, 700, 0xABL, true, new TransferIndex(2))));

        assertEquals(700, rt.getTransfered());
        assertTrue(_slave.getTransfers().isEmpty(), "A finished transfer is forgotten");
        assertTrue(_slave.isOnline());
    }

    @Test
    public void testStatusWhileOfflineStopsTheReader() throws Exception {
        addTransfer(3);
        _slave._online = false;

        assertFalse(_slave.handleTransferStatus(new TransferStatus(0, 0, 0, true, new TransferIndex(3))));
    }

    @Test
    public void testStatusForUnknownTransferIsIgnored() throws Exception {
        RemoteTransfer other = addTransfer(4);
        // e.g. the final status a slave sends for a stale send/receive, after the transfer was already finished
        TransferStatus late = new TransferStatus(new TransferIndex(99), new IOException("Transfer 99 no longer exists"));

        assertTrue(_slave.handleTransferStatus(late), "The reader goes on");

        assertTrue(_slave.isOnline(), "A late status must not drop the slave");
        assertNull(_slave._offlineReason);
        assertSame(other, _slave.getTransfer(new TransferIndex(4)), "Other transfers are untouched");
    }

    @Test
    public void testProgressStatusForUnknownTransferIsIgnored() throws Exception {
        // after a reconnect the slave keeps sending a progress status every second
        for (int i = 0; i < 3; i++) {
            assertTrue(_slave.handleTransferStatus(new TransferStatus(10, 500, 0, false, new TransferIndex(98))));
        }
        assertTrue(_slave.isOnline());
        assertTrue(_slave.getTransfers().isEmpty());
    }
}
