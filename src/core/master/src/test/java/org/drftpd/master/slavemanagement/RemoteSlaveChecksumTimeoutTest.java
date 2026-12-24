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

import org.drftpd.common.exceptions.AsyncResponseException;
import org.drftpd.common.exceptions.AsyncResponseException;
import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.master.exceptions.SlaveResponseTimeoutException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.exceptions.UnsupportedSlaveCommandException;
import org.drftpd.master.protocol.BasicIssuer;
import org.drftpd.slave.network.AsyncResponseChecksum;
import org.drftpd.slave.protocol.SlaveProtocolCentral;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.net.Socket;
import java.net.SocketTimeoutException;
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
        connect();
    }

    private void connect() throws Exception {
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

    private static AsyncResponse unknownCommand(AsyncCommandArgument c) {
        // what SlaveProtocolCentral.handleCommand answers without a handler
        return new AsyncResponseException(c.getIndex(),
                new Exception(c.getName() + SlaveProtocolCentral.OPERATION_NOT_SUPPORTED));
    }

    @Test
    public void testUnknownCommandKeepsAnOlderSlaveOnlineIfAskedTo() throws Exception {
        _slave._replies = RemoteSlaveChecksumTimeoutTest::unknownCommand;
        long generation = _slave.getConnectionGeneration();
        String index = SlaveManager.getBasicIssuer().issueChecksumToSlave(_slave, "/dir/x");
        RemoteIOException e = assertThrows(RemoteIOException.class,
                () -> _slave.fetchResponseKeepOnline(index, generation));
        assertInstanceOf(UnsupportedSlaveCommandException.class, e.getCause());
        assertTrue(_slave.isOnline());
        assertPoolComplete();
    }

    @Test
    public void testOtherExceptionsAndOtherCommandsStillDropTheSlave() throws Exception {
        _slave._replies = c -> new AsyncResponseException(c.getIndex(), new Exception("Unable to invoke"));
        long generation = _slave.getConnectionGeneration();
        String index = SlaveManager.getBasicIssuer().issueChecksumToSlave(_slave, "/dir/x");
        assertThrows(SlaveUnavailableException.class, () -> _slave.fetchResponseKeepOnline(index, generation));
        assertFalse(_slave.isOnline());

        connect();
        _slave._replies = RemoteSlaveChecksumTimeoutTest::unknownCommand;
        String index2 = SlaveManager.getBasicIssuer().issueChecksumToSlave(_slave, "/dir/x");
        assertThrows(SlaveUnavailableException.class, () -> _slave.fetchResponse(index2));
        assertFalse(_slave.isOnline());
    }

    @Test
    public void testFetchChecksumFromIndexTimeoutKeepsSlaveOnline() throws Exception {
        _slave._replies = c -> null;
        long generation = _slave.getConnectionGeneration();
        String index = SlaveManager.getBasicIssuer().issueChecksumToSlave(_slave, "/dir/big");

        RemoteIOException e = assertThrows(RemoteIOException.class,
                () -> _slave.fetchChecksumFromIndex(index, generation));

        assertInstanceOf(SlaveResponseTimeoutException.class, e.getCause());
        assertTrue(_slave.isOnline());
        assertFalse(_slave.storeResponse(new AsyncResponseChecksum(index, 1L)));
        assertPoolComplete();
    }

    @Test
    public void testFetchChecksumFromIndexOfOldConnectionLeavesNewConnectionAlone() throws Exception {
        _slave._replies = c -> null;
        long generation = _slave.getConnectionGeneration();
        String index = SlaveManager.getBasicIssuer().issueChecksumToSlave(_slave, "/dir/big");

        // the slave reconnects between the command and the wait for its reply: the new pool holds the index again
        _slave.resetIndexes();

        assertThrows(SlaveUnavailableException.class, () -> _slave.fetchChecksumFromIndex(index, generation));

        assertTrue(_slave.isOnline(), "The new connection is not dropped for a command of the old one");
        assertEquals(0, _slave.timedOutIndexCount(), "An index of the old connection is never marked timed out");
        // a command of the new connection that gets the same index keeps its genuine reply
        _slave._replies = c -> new AsyncResponseChecksum(c.getIndex(), 0xBEEFL);
        assertEquals(0xBEEFL, _slave.getCheckSumForPath("/dir/big"));
        assertPoolComplete();
    }

    @Test
    public void testDeprecatedFetchChecksumFromIndexNeverMarksAnIndexTimedOut() throws Exception {
        // it reads the generation after the command was issued, so it cannot tell an index of the old connection
        // from one of the new: it keeps the behaviour it had before (a timeout sets the slave offline)
        _slave._replies = c -> null;
        String index = SlaveManager.getBasicIssuer().issueChecksumToSlave(_slave, "/dir/big");
        _slave.resetIndexes();

        assertThrows(SlaveUnavailableException.class, () -> _slave.fetchChecksumFromIndex(index));

        assertEquals(0, _slave.timedOutIndexCount(),
                "An index of the old connection must not be marked timed out on the new connection");
    }

    @Test
    public void testOtherCommandTimeoutStillSetsSlaveOffline() throws Exception {
        _slave._replies = c -> null;
        String index = SlaveManager.getBasicIssuer().issueStatusToSlave(_slave);

        assertThrows(SlaveUnavailableException.class, () -> _slave.fetchResponse(index, TIMEOUT_MILLIS));

        assertFalse(_slave.isOnline(), "Unchanged: other commands still drop a slave that does not answer");
        assertTrue(_socket._closed);
    }

    /** Times out MAX_TIMED_OUT_INDEXES checksums and returns their indexes; the slave stays online. */
    private List<String> timeOutChecksums() {
        _slave._replies = c -> null;
        List<String> indexes = new ArrayList<>();
        for (int i = 0; i < RemoteSlave.MAX_TIMED_OUT_INDEXES; i++) {
            int sent = _slave._sent.size();
            assertThrows(SlaveResponseTimeoutException.class, () -> _slave.getCheckSumForPath("/dir/stuck"));
            assertTrue(_slave.isOnline());
            indexes.add(_slave._sent.get(sent).getIndex());
        }
        assertEquals(RemoteSlave.MAX_TIMED_OUT_INDEXES, _slave.timedOutIndexCount());
        return indexes;
    }

    @Test
    public void testTooManyMissingLateRepliesSetSlaveOffline() throws Exception {
        timeOutChecksums();

        // one more: the slave answers pings but not checksums (stuck disk), drop it as before so the
        // reconnect rebuilds the pool instead of leaking one index per timeout until none is left
        assertThrows(SlaveUnavailableException.class, () -> _slave.getCheckSumForPath("/dir/stuck"));

        assertFalse(_slave.isOnline(), "A slave that owes too many late checksum replies must be set offline");
        assertTrue(_socket._closed);
    }

    @Test
    public void testLateRepliesReturnTheirIndexes() throws Exception {
        for (String index : timeOutChecksums()) {
            assertFalse(_slave.storeResponse(new AsyncResponseChecksum(index, 1L)));
        }
        assertEquals(0, _slave.timedOutIndexCount(), "Each late reply gives its index back");

        // the cap counts the replies still missing, not every timeout ever
        for (String index : timeOutChecksums()) {
            assertFalse(_slave.storeResponse(new AsyncResponseChecksum(index, 1L)));
        }
        assertTrue(_slave.isOnline());
        assertPoolComplete();
    }

    @Test
    public void testReconnectDropsTimedOutIndexes() throws Exception {
        timeOutChecksums();

        _slave.resetIndexes();

        assertEquals(0, _slave.timedOutIndexCount());
        assertPoolComplete();
    }

    @Test
    public void testSocketTimeoutSentByTheSlaveIsNotAMasterTimeout() throws Exception {
        // the slave's own I/O timed out: an ordinary I/O error, which getCheckSumFromSlave() still answers by
        // setting the slave offline (see FileHandleChecksumTest)
        _slave._replies = c -> new AsyncResponseException(c.getIndex(), new SocketTimeoutException("Read timed out"));

        SocketTimeoutException e = assertThrows(SocketTimeoutException.class,
                () -> _slave.getCheckSumForPath("/dir/file"));

        assertFalse(e instanceof SlaveResponseTimeoutException);
        assertEquals(0, _slave.timedOutIndexCount());
        assertPoolComplete();
    }
}
