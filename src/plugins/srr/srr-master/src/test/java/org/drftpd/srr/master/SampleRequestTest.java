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
package org.drftpd.srr.master;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.slave.protocol.SlaveProtocolCentral;
import org.drftpd.srr.common.AsyncResponseSample;
import org.drftpd.srr.common.SampleResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.drftpd.srr.master.SrrBuilderTest.*;
import static org.junit.jupiter.api.Assertions.*;

/** The sample command through the real issuer, RemoteSlave and slave command dispatcher, without a network. */
public class SampleRequestTest {

    private static class ConnectedSocket extends Socket {
        @Override
        public boolean isConnected() {
            return true;
        }
    }

    private static class ScriptedSlave extends RemoteSlave {
        final List<String> sent = new ArrayList<>();
        Function<AsyncCommandArgument, AsyncResponse> replies;

        ScriptedSlave() {
            super("oldslave");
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
        public synchronized void sendCommand(AsyncCommandArgument command) throws SlaveUnavailableException {
            super.sendCommand(command);
            sent.add(command.getName());
            try {
                call("storeResponse", new Class<?>[]{AsyncResponse.class}, replies.apply(command));
                call("wakeCommandWaiters", new Class<?>[0]);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        void call(String name, Class<?>[] types, Object... args) throws ReflectiveOperationException {
            Method m = RemoteSlave.class.getDeclaredMethod(name, types);
            m.setAccessible(true);
            m.invoke(this, args);
        }

        void set(String name, Object value) throws ReflectiveOperationException {
            Field f = RemoteSlave.class.getDeclaredField(name);
            f.setAccessible(true);
            f.set(this, value);
        }
    }

    private static class StubFile extends FileHandle {
        final RemoteSlave slave;
        boolean uploading;

        StubFile(String path, RemoteSlave slave) {
            super(path);
            this.slave = slave;
        }

        @Override
        public boolean isUploading() {
            return uploading;
        }

        @Override
        public Collection<RemoteSlave> getAvailableSlaves() {
            return List.of(slave);
        }
    }

    private final ScriptedSlave slave = new ScriptedSlave();
    private final FakeSource source = release();
    private boolean uploading;

    @BeforeEach
    public void setUp() throws Exception {
        slave.call("resetIndexes", new Class<?>[0]);
        slave.set("_socket", new ConnectedSocket());
        slave.set("_sout", new ObjectOutputStream(new ByteArrayOutputStream()));
        source.real = (path, maxBytes) -> {
            StubFile file = new StubFile("/MOVIES/rel/" + path, slave);
            file.uploading = uploading;
            return VfsReleaseSource.fetchSample(file, new SrrIssuer(), maxBytes);
        };
    }

    @Test
    public void aSlaveWithoutTheCommandStaysOnlineAndTheSrrIsBuilt() {
        // this module has no SrrHandler on its class path: the dispatcher answers as a slave without the command
        SlaveProtocolCentral oldSlave = new SlaveProtocolCentral(null);
        assertFalse(oldSlave._handlersMap.containsKey("srrSample"));
        slave.replies = oldSlave::handleCommand;
        sample(source, "Sample/a.mkv", null);
        sample(source, "Sample/b.mkv", null);

        List<String> lines = new ArrayList<>();
        AbstractAppender appender = new AbstractAppender("srr-test", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel().isMoreSpecificThan(Level.INFO)) {
                    lines.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        appender.start();
        Logger root = (Logger) LogManager.getRootLogger();
        root.addAppender(appender);
        BuildResult r;
        try {
            r = builder("samples.enabled", "true").build(source);
        } finally {
            root.removeAppender(appender);
        }

        assertTrue(slave.isOnline(), "an older slave must stay online");
        assertEquals(List.of("srrSample", "srrSample"), slave.sent);
        assertEquals(BuildResult.Status.BUILT, r.getStatus());
        assertNull(r.getDraft(), "no retry");
        assertArrayEquals(srr(source, Map.of()), r.getSrr());
        assertEquals(1, lines.size(), lines.toString());
        assertTrue(lines.get(0).contains("slave oldslave runs an older version"), lines.get(0));
    }

    @Test
    public void aSampleThatIsStillUploadedIsMissingAndTheSlaveIsNotAsked() {
        slave.replies = c -> new AsyncResponseSample(c.getIndex(), SampleResult.ok(new byte[]{1}));
        sample(source, "Sample/a.mkv", null);
        uploading = true;
        SrrBuilder builder = builder("samples.enabled", "true");
        BuildResult r = builder.build(source);
        assertTrue(slave.sent.isEmpty());
        assertNotNull(r.getDraft());
        assertTrue(r.getMessage().contains("still being uploaded"), r.getMessage());

        uploading = false;
        r = builder.build(source, r.getDraft());
        assertNull(r.getDraft());
        assertArrayEquals(srr(source, Map.of("Sample/a.srs", new byte[]{1})), r.getSrr());
    }
}
