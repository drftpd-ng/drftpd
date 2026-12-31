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
import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.master.exceptions.SlaveResponseTimeoutException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.net.Socket;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A command that older slaves do not know must never cost the connection to a slave. */
public class RemoteSlaveOptionalResponseTest {

    private static class ConnectedSocket extends Socket {
        @Override
        public boolean isConnected() {
            return true;
        }
    }

    private static class ScriptedSlave extends RemoteSlave {
        private Function<String, AsyncResponse> _reply;

        ScriptedSlave() {
            super("scripted");
        }

        @Override
        public String getProperty(String name, String def) {
            return def;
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
            AsyncResponse reply = _reply.apply(rac.getIndex());
            if (reply != null) {
                storeResponse(reply);
                wakeCommandWaiters();
            }
        }
    }

    private ScriptedSlave _slave;

    @BeforeEach
    public void setUp() throws Exception {
        _slave = new ScriptedSlave();
        _slave.resetIndexes();
        set("_socket", new ConnectedSocket());
        set("_sout", new ObjectOutputStream(new ByteArrayOutputStream()));
    }

    private void set(String name, Object value) throws ReflectiveOperationException {
        Field f = RemoteSlave.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(_slave, value);
    }

    private AsyncResponse ask(Function<String, AsyncResponse> reply) throws Exception {
        _slave._reply = reply;
        long generation = _slave.getConnectionGeneration();
        String index = _slave.fetchIndex();
        _slave.sendCommand(new AsyncCommandArgument(index, "aNewCommand", ""));
        return _slave.fetchOptionalResponse(index, 200, generation);
    }

    private void assertUnharmed() throws SlaveUnavailableException {
        assertTrue(_slave.isOnline());
        Set<String> indexes = new HashSet<>();
        for (int i = 0; i < 256; i++) {
            assertTrue(indexes.add(_slave.fetchIndex()), "index handed out twice");
        }
    }

    @Test
    public void theReplyIsReturned() throws Exception {
        AsyncResponse[] sent = new AsyncResponse[1];
        assertSame(ask(index -> sent[0] = new AsyncResponse(index)), sent[0]);
        assertUnharmed();
    }

    @Test
    public void nullWhenTheSlaveDoesNotKnowTheCommand() throws Exception {
        // what SlaveProtocolCentral of every version answers
        assertNull(ask(index -> new AsyncResponseException(index,
                new Exception("aNewCommand - Operation Not Supported"))));
        assertUnharmed();
    }

    @Test
    public void anErrorOnTheSlaveIsNotTheEndOfTheConnection() throws Exception {
        RemoteIOException e = assertThrows(RemoteIOException.class,
                () -> ask(index -> new AsyncResponseException(index, new IllegalStateException("boom"))));
        assertTrue(e.getCause().getMessage().contains("boom"));
        IOException io = new IOException("disk");
        e = assertThrows(RemoteIOException.class, () -> ask(index -> new AsyncResponseException(index, io)));
        assertSame(io, e.getCause());
        assertUnharmed();
    }

    @Test
    public void aLateReplyIsDiscarded() throws Exception {
        String[] late = new String[1];
        RemoteIOException e = assertThrows(RemoteIOException.class, () -> ask(index -> {
            late[0] = index;
            return null;
        }));
        assertInstanceOf(SlaveResponseTimeoutException.class, e.getCause());
        assertFalse(_slave.storeResponse(new AsyncResponse(late[0])));
        assertUnharmed();
    }
}
