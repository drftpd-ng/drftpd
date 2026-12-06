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
package org.drftpd.slave.protocol;

import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.common.slave.TransferIndex;
import org.drftpd.common.slave.TransferStatus;
import org.drftpd.slave.Slave;
import org.drftpd.slave.network.AsyncResponseTransferStatus;
import org.drftpd.slave.network.Transfer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A send or receive for a transfer the slave no longer has (its connection timed out or was aborted before the
 * command arrived) is answered like a transfer that failed at once, instead of a NullPointerException that the
 * master treats as a fatal slave error.
 */
public class BasicHandlerStaleTransferTest {

    /** A slave without any transfer that records the responses sent outside the handler's return value. */
    static class StubSlave extends Slave {
        // never run: instances are made without calling a constructor (see newStubSlave)
        StubSlave() throws Exception {
            super(null);
        }

        List<AsyncResponse> sent;

        @Override
        public Transfer getTransfer(TransferIndex index) {
            return null;
        }

        @Override
        public synchronized void sendResponse(AsyncResponse response) {
            sent.add(response);
        }
    }

    // the handler's constructor already asks for the slave, before its own fields are set
    private static StubSlave _slave;

    static class TestHandler extends BasicHandler {
        TestHandler() {
            super(null);
        }

        @Override
        public Slave getSlaveObject() {
            return _slave;
        }
    }

    private static StubSlave newStubSlave() throws Exception {
        Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object unsafe = f.get(null);
        StubSlave slave = (StubSlave) unsafe.getClass().getMethod("allocateInstance", Class.class)
                .invoke(unsafe, StubSlave.class);
        slave.sent = new ArrayList<>();
        return slave;
    }

    private TestHandler _handler;

    @BeforeEach
    public void setUp() throws Exception {
        _slave = newStubSlave();
        _handler = new TestHandler();
    }

    /** type, position, transfer index, address, path, min speed, max speed: as BasicIssuer sends them */
    private static AsyncCommandArgument command(String name) {
        return new AsyncCommandArgument("0a", name,
                new String[]{"I", "0", "42", "127.0.0.1", "/dir/file", "0", "0"});
    }

    private void assertFailedAtOnce(AsyncResponse returned) {
        // the master's waiting thread is released with an ordinary reply...
        assertEquals(1, _slave.sent.size());
        assertEquals("0a", _slave.sent.get(0).getIndex());
        assertEquals(AsyncResponse.class, _slave.sent.get(0).getClass());
        // ...then the transfer ends with an I/O error, like a transfer that failed
        AsyncResponseTransferStatus status = assertInstanceOf(AsyncResponseTransferStatus.class, returned);
        TransferStatus ts = status.getTransferStatus();
        assertEquals(new TransferIndex(42), ts.getTransferIndex());
        assertTrue(ts.isFinished());
        assertTrue(ts.threwException());
        assertInstanceOf(IOException.class, ts.getThrowable());
    }

    @Test
    public void testStaleSend() {
        assertFailedAtOnce(_handler.handleSend(command("send")));
    }

    @Test
    public void testStaleReceive() {
        assertFailedAtOnce(_handler.handleReceive(command("receive")));
    }
}
