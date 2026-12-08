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
import org.drftpd.common.network.AsyncCommand;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.protocol.BasicIssuer;
import org.drftpd.slave.network.AsyncResponseChecksum;
import org.drftpd.slave.protocol.QueuedOperation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A slave on one stable connection, driven through the real BasicIssuer, sendCommand and fetchResponse; the
 * "slave side" answers each command as it is sent. Apart from the last test, these pin the behaviour from before
 * the connection generation reached sendCommand, setOffline and the delete/rename helpers, and pass on that code.
 */
public class RemoteSlaveStableConnectionTest {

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

    /** Answers every command it sends with the scripted reply (none for null). Does not write to disk. */
    private static class ScriptedSlave extends RemoteSlave {
        final List<AsyncCommandArgument> _sent = new ArrayList<>();
        volatile Function<AsyncCommandArgument, AsyncResponse> _replies = c -> new AsyncResponse(c.getIndex());

        ScriptedSlave() {
            super("scripted");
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
        connectNewSlave();
    }

    private void connectNewSlave() throws Exception {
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

    private List<String> sentNames() {
        List<String> names = new ArrayList<>();
        for (AsyncCommandArgument c : _slave._sent) {
            names.add(c.getName());
        }
        return names;
    }

    /** Every index is back in the pool exactly once. */
    private void assertPoolComplete() throws SlaveUnavailableException {
        Set<String> indexes = new HashSet<>();
        for (int i = 0; i < 256; i++) {
            assertTrue(indexes.add(_slave.fetchIndex()), "index handed out twice");
        }
    }

    @Test
    public void testCommandsAreSentAndAnswered() throws Exception {
        _slave.simpleDelete("/dir/file");
        _slave.simpleRename("/dir/a", "/dir", "b");
        _slave._replies = c -> new AsyncResponseChecksum(c.getIndex(), 0xCAFEL);
        assertEquals(0xCAFEL, _slave.getCheckSumForPath("/dir/b"));
        _slave._replies = c -> new AsyncResponse(c.getIndex());
        _slave.setAvailable(true);
        assertTrue(_slave.isAvailablePing());
        String index = SlaveManager.getBasicIssuer().issueStatusToSlave(_slave);
        assertNotNull(_slave.fetchResponse(index, 1000));

        assertEquals(List.of("delete", "rename", "checksum", "ping", "status"), sentNames());
        assertTrue(_slave.isOnline());
        assertFalse(_socket._closed);
        assertTrue(_slave.getRenameQueue().isEmpty());
        assertPoolComplete();
    }

    @Test
    public void testDeleteOfMissingFileKeepsSlaveOnline() throws Exception {
        _slave._replies = c -> new AsyncResponseException(c.getIndex(), new FileNotFoundException("gone"));
        _slave.simpleDelete("/dir/file");
        assertEquals(List.of("delete"), sentNames());
        assertTrue(_slave.isOnline());
        assertTrue(_slave.getRenameQueue().isEmpty());
    }

    @Test
    public void testDeleteErrorDropsSlaveAndQueuesDelete() {
        _slave._replies = c -> new AsyncResponseException(c.getIndex(), new IOException("Input/output error"));
        _slave.simpleDelete("/dir/file");
        assertEquals(List.of("delete"), sentNames());
        assertFalse(_slave.isOnline());
        assertTrue(_socket._closed);
        QueuedOperation op = _slave.getRenameQueue().peek();
        assertNotNull(op);
        assertEquals("/dir/file", op.getSource());
        assertNull(op.getDestination());
        assertEquals(1, _slave.getRenameQueue().size());
    }

    @Test
    public void testRenameErrorDropsSlaveAndQueuesRename() {
        _slave._replies = c -> new AsyncResponseException(c.getIndex(), new IOException("Input/output error"));
        _slave.simpleRename("/dir/a", "/dir", "b");
        assertEquals(List.of("rename"), sentNames());
        assertFalse(_slave.isOnline());
        QueuedOperation op = _slave.getRenameQueue().peek();
        assertNotNull(op);
        assertEquals("/dir/a", op.getSource());
        assertEquals("/dir/b", op.getDestination());
        assertEquals(1, _slave.getRenameQueue().size());
    }

    @Test
    public void testCommandsWithoutPoolIndexAndIndexesFromOtherThreadsAreSent() throws Exception {
        _slave._replies = c -> null;
        _slave.sendCommand(new AsyncCommand("remergePause", "remergePause"));
        // an index taken on another thread and sent from this one (no issuer does it, but plugins may)
        AtomicReference<String> other = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                other.set(_slave.fetchIndex());
            } catch (SlaveUnavailableException e) {
                throw new AssertionError(e);
            }
        });
        t.start();
        t.join();
        _slave.sendCommand(new AsyncCommand(other.get(), "ping"));
        assertEquals(List.of("remergePause", "ping"), sentNames());
    }

    @Test
    public void testKickAndShutdownDisconnect() throws Exception {
        _slave.setOffline("Slave kicked by admin");
        assertFalse(_slave.isOnline());
        assertTrue(_socket._closed);

        connectNewSlave();
        _slave._replies = c -> null;
        _slave.shutdown();
        assertEquals(List.of("shutdown"), sentNames());
        assertFalse(_slave.isOnline());
        assertTrue(_socket._closed);
    }

    /** New behaviour: a thread working for one connection (the initial remerge) sends nothing on a later one. */
    @Test
    public void testThreadPinnedToConnectionSendsNothingAfterReconnect() throws Exception {
        _slave._replies = c -> null;
        long generation = _slave.getConnectionGeneration();
        _slave.runForConnection(generation, () -> {
            _slave.sendCommand(new AsyncCommand("remergePause", "remergePause"));
            // a reconnect between the remerge thread's generation check and its next command
            _slave.resetIndexes();
            assertThrows(SlaveUnavailableException.class,
                    () -> _slave.sendCommand(new AsyncCommand("remergeResume", "remergeResume")));
            assertThrows(SlaveUnavailableException.class,
                    () -> SlaveManager.getBasicIssuer().issueRemergeToSlave(_slave, "/", false, 0L, 0L, false));
        });
        assertEquals(List.of("remergePause"), sentNames());
        // other threads, and this one once unpinned, send as usual
        _slave.sendCommand(new AsyncCommand("remergeResume", "remergeResume"));
        assertEquals(List.of("remergePause", "remergeResume"), sentNames());
    }

    @Test
    public void testSendWithoutOutputStreamIsUnavailable() throws Exception {
        // setOffline nulls the stream: a sender that still sees the socket must not get a NullPointerException
        field(RemoteSlave.class, "_sout").set(_slave, null);
        assertThrows(SlaveUnavailableException.class,
                () -> _slave.sendCommand(new AsyncCommand("remergePause", "remergePause")));
    }

    /** New behaviour (fails on the code before it): an index of the previous pool is not sent on a new connection. */
    @Test
    public void testIndexTakenBeforeReconnectIsNotSentOnNewConnection() throws Exception {
        String stale = _slave.fetchIndex();
        // the slave drops and reconnects (setOffline + connect) before this thread sends its command
        _slave.resetIndexes();
        assertThrows(SlaveUnavailableException.class,
                () -> _slave.sendCommand(new AsyncCommandArgument(stale, "delete", "/dir/file")));
        assertTrue(_slave._sent.isEmpty(), "sent on the new connection: its reply would go to the next user of "
                + stale);
        // an index of the new pool is sent as usual
        _slave.simpleDelete("/dir/file");
        assertEquals(List.of("delete"), sentNames());
    }
}
