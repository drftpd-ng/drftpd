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
import org.drftpd.common.protocol.HandshakeWrapper;
import org.drftpd.common.util.BindAddressList;
import org.drftpd.slave.Slave;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One handler that can't be created must not stop the others from loading. The master still refuses the slave when
 * it needs the protocol of the handler that failed.
 */
public class SlaveProtocolCentralHandlersTest {

    public static class BrokenHandler extends AbstractHandler {
        public BrokenHandler(SlaveProtocolCentral central) {
            super(central);
            throw new IllegalStateException("broken on purpose");
        }

        @Override
        public String getProtocolName() {
            return "BrokenProtocol";
        }

        public AsyncResponse handleBroken(AsyncCommandArgument ac) {
            return null;
        }
    }

    public static class MissingClassHandler extends AbstractHandler {
        public MissingClassHandler(SlaveProtocolCentral central) {
            super(central);
        }

        @Override
        public String getProtocolName() {
            throw new NoClassDefFoundError("on/purpose");
        }

        public AsyncResponse handleMissingClass(AsyncCommandArgument ac) {
            return null;
        }
    }

    public static class WorkingHandler extends AbstractHandler {
        public WorkingHandler(SlaveProtocolCentral central) {
            super(central);
        }

        @Override
        public String getProtocolName() {
            return "WorkingProtocol";
        }

        public AsyncResponse handleWorking(AsyncCommandArgument ac) {
            return null;
        }
    }

    /** The connection to the master: hands out the list of the master and keeps the reply. */
    static class FakeSlave extends Slave {
        private List<String> _protocols;
        private ByteArrayOutputStream _reply;

        private FakeSlave() throws Exception {
            super(null); // never called, the constructor of Slave connects to the master
        }

        static FakeSlave create(List<String> protocols) throws Exception {
            Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            f.setAccessible(true);
            Object unsafe = f.get(null);
            FakeSlave slave = (FakeSlave) unsafe.getClass().getMethod("allocateInstance", Class.class)
                    .invoke(unsafe, FakeSlave.class);
            slave._protocols = protocols;
            slave._reply = new ByteArrayOutputStream();
            return slave;
        }

        @Override
        public Object readFromMaster() {
            return _protocols;
        }

        @Override
        public BindAddressList getDataBindIPs() {
            return BindAddressList.of("bind.ip");
        }

        @Override
        public ObjectOutputStream getOutputStream() {
            try {
                return new ObjectOutputStream(_reply);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        HandshakeWrapper reply() throws Exception {
            try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(_reply.toByteArray()))) {
                return (HandshakeWrapper) in.readObject();
            }
        }
    }

    @TempDir
    Path _dir;

    private ClassLoader _before;
    private URLClassLoader _loader;

    /** Registers the handlers of this test in front of the real ones, for this test only. */
    @BeforeEach
    public void register() throws Exception {
        Path services = Files.createDirectories(_dir.resolve("META-INF/services"));
        Files.writeString(services.resolve(AbstractHandler.class.getName()), BrokenHandler.class.getName() + "\n"
                + MissingClassHandler.class.getName() + "\n" + WorkingHandler.class.getName() + "\n");
        _before = Thread.currentThread().getContextClassLoader();
        _loader = new URLClassLoader(new URL[]{_dir.toUri().toURL()}, null) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                return _before.loadClass(name);
            }

            @Override
            public java.util.Enumeration<URL> getResources(String name) throws IOException {
                List<URL> all = new java.util.ArrayList<>(java.util.Collections.list(findResources(name)));
                all.addAll(java.util.Collections.list(_before.getResources(name)));
                return java.util.Collections.enumeration(all);
            }
        };
        Thread.currentThread().setContextClassLoader(_loader);
    }

    @AfterEach
    public void unregister() throws Exception {
        Thread.currentThread().setContextClassLoader(_before);
        _loader.close();
    }

    @Test
    public void theOtherHandlersAreLoaded() throws Exception {
        SlaveProtocolCentral central = new SlaveProtocolCentral(FakeSlave.create(List.of()));

        assertTrue(central._handlersMap.containsKey("working"));
        assertTrue(central._handlersMap.containsKey("ping"), "the handler of the core");
        assertTrue(central._protocols.contains("WorkingProtocol"));
        assertFalse(central._handlersMap.containsKey("broken"));
        assertFalse(central._handlersMap.containsKey("missingClass"));
        assertFalse(central._protocols.contains("BrokenProtocol"));
    }

    @Test
    public void handshakeSucceedsWithoutTheBrokenProtocol() throws Exception {
        FakeSlave slave = FakeSlave.create(List.of("BasicProtocol", "WorkingProtocol"));

        new SlaveProtocolCentral(slave).handshakeWithMaster();

        assertTrue(slave.reply().pluginStatus());
    }

    @Test
    public void handshakeStillFailsForAMissingProtocol() throws Exception {
        for (String missing : List.of("BrokenProtocol", "NoSuchProtocol")) {
            FakeSlave slave = FakeSlave.create(List.of("WorkingProtocol", missing));

            assertThrows(RuntimeException.class, () -> new SlaveProtocolCentral(slave).handshakeWithMaster());

            HandshakeWrapper reply = slave.reply();
            assertFalse(reply.pluginStatus());
            assertEquals(missing + " was not found.", reply.getException().getMessage());
        }
    }
}
