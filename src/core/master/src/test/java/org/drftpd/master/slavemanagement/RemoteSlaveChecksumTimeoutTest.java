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

import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.master.exceptions.SlaveResponseTimeoutException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.protocol.BasicIssuer;
import org.drftpd.slave.network.AsyncResponseChecksum;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A checksum the slave does not answer in time ends with a {@link SlaveResponseTimeoutException} and the slave
 * stays online; its index is recycled when the late reply arrives. Every other command still drops the slave on a
 * timeout, as before.
 */
public class RemoteSlaveChecksumTimeoutTest {

    private static final int TIMEOUT_MILLIS = 300;

    /** Connected until closed; never touches the network. */
    private static class ConnectedSocket extends Socket {
        volatile boolean _closed;

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public synchronized void close() {
            _closed = true;
        }
    }

    /** Answers every command it sends with the scripted reply (none for null), with a short timeout. */
    private static class ScriptedSlave extends RemoteSlave {
        final List<AsyncCommandArgument> _sent = new ArrayList<>();
        volatile Function<AsyncCommandArgument, AsyncResponse> _replies = c -> new AsyncResponse(c.getIndex());

        ScriptedSlave() {
            super("scripted");
        }

        @Override
        public String getProperty(String name, String def) {
            return "timeout".equals(name) ? Integer.toString(TIMEOUT_MILLIS) : def;
        }

        @Override
        public void setProperty(String name, String value) {
        }

        @Override
        public void commit() {
        }

        @Override
        public synchronized void sendCommand(AsyncCommandArgument rac) throws SlaveUnavailableException {
            super.sendCommand(rac);
            _sent.add(rac);
            AsyncResponse reply = _replies.apply(rac);
            if (reply != null) {
                storeResponse(reply);
                wakeCommandWaiters();
            }
        }
    }

    private Object _previousIssuer;
    private ScriptedSlave _slave;
    private ConnectedSocket _socket;

    private static Field field(Class<?> c, String name) throws NoSuchFieldException {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    @BeforeEach
    public void setUp() throws Exception {
        Field issuer = field(SlaveManager.class, "_basicIssuer");
        _previousIssuer = issuer.get(null);
        issuer.set(null, new BasicIssuer());
        _slave = new ScriptedSlave();
        _slave.resetIndexes();
        _socket = new ConnectedSocket();
        field(RemoteSlave.class, "_socket").set(_slave, _socket);
        field(RemoteSlave.class, "_sout").set(_slave, new ObjectOutputStream(new ByteArrayOutputStream()));
    }

    @AfterEach
    public void tearDown() throws Exception {
        field(SlaveManager.class, "_basicIssuer").set(null, _previousIssuer);
    }

    /** Every index is back in the pool exactly once. */
    private void assertPoolComplete() throws SlaveUnavailableException {
        Set<String> indexes = new HashSet<>();
        for (int i = 0; i < 256; i++) {
            assertTrue(indexes.add(_slave.fetchIndex()), "index handed out twice");
        }
    }

    @Test
    public void testChecksumAnsweredInTime() throws Exception {
        _slave._replies = c -> new AsyncResponseChecksum(c.getIndex(), 0xCAFEL);
        assertEquals(0xCAFEL, _slave.getCheckSumForPath("/dir/file"));
        assertTrue(_slave.isOnline());
        assertPoolComplete();
    }

    @Test
    public void testChecksumTimeoutKeepsSlaveOnline() throws Exception {
        _slave._replies = c -> null;

        assertThrows(SlaveResponseTimeoutException.class, () -> _slave.getCheckSumForPath("/dir/big"));

        assertTrue(_slave.isOnline(), "A checksum timeout must not set the slave offline");
        assertFalse(_socket._closed);
        String index = _slave._sent.get(0).getIndex();

        // the late reply is discarded and its index recycled, not taken for the reply of a later command
        assertFalse(_slave.storeResponse(new AsyncResponseChecksum(index, 0xDEADL)));
        _slave._replies = c -> new AsyncResponseChecksum(c.getIndex(), 0xBEEFL);
        assertEquals(0xBEEFL, _slave.getCheckSumForPath("/dir/big"));
        assertPoolComplete();
    }

    @Test
    public void testFetchChecksumFromIndexTimeoutKeepsSlaveOnline() throws Exception {
        _slave._replies = c -> null;
        String index = SlaveManager.getBasicIssuer().issueChecksumToSlave(_slave, "/dir/big");

        RemoteIOException e = assertThrows(RemoteIOException.class, () -> _slave.fetchChecksumFromIndex(index));

        assertInstanceOf(SlaveResponseTimeoutException.class, e.getCause());
        assertTrue(_slave.isOnline());
        assertFalse(_slave.storeResponse(new AsyncResponseChecksum(index, 1L)));
        assertPoolComplete();
    }

    @Test
    public void testOtherCommandTimeoutStillSetsSlaveOffline() throws Exception {
        _slave._replies = c -> null;
        String index = SlaveManager.getBasicIssuer().issueStatusToSlave(_slave);

        assertThrows(SlaveUnavailableException.class, () -> _slave.fetchResponse(index, TIMEOUT_MILLIS));

        assertFalse(_slave.isOnline(), "Unchanged: other commands still drop a slave that does not answer");
        assertTrue(_socket._closed);
    }
}
