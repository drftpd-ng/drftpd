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
package org.drftpd.traffic.master;

import org.drftpd.master.GlobalContext;
import org.drftpd.master.Master;
import org.drftpd.master.config.ConfigInterface;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.javabeans.BeanUser;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.traffic.master.types.ban.TrafficBan;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a Ban type does to the file and the connections of the banned user.
 */
class TrafficBanTest {

    private static final class Context extends GlobalContext {
        private static void install(ConfigInterface config) throws Exception {
            Context context = new Context();
            field(GlobalContext.class, "_config").set(context, config);
            _gctx = context;
        }
    }

    private static final class Connection extends BaseFtpConnection {
        private final String name;
        private final List<String> calls = new ArrayList<>();

        private Connection(String name) {
            this.name = name;
        }

        @Override
        public String getUsername() {
            return name;
        }

        @Override
        public synchronized void printOutput(Object o) {
            calls.add("reply");
        }

        @Override
        public void abortCommand() {
            calls.add("abort");
        }

        @Override
        public void stop() {
            calls.add("stop");
        }
    }

    private static final class File extends FileHandle {
        private int deleted;

        private File() {
            super("/release/file.r00");
        }

        @Override
        public void deleteUnchecked() {
            deleted++;
        }
    }

    private List<BaseFtpConnection> _connections;
    private Object _previousMaster;

    private static Field field(Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @BeforeEach
    void setUp() throws Exception {
        Properties main = new Properties();
        Context.install((ConfigInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ConfigInterface.class},
                (proxy, method, args) -> method.getName().equals("getMainProperties") ? main : null));
        // a Master without its sockets and its slave manager, only the list of connections is used
        Field unsafe = field(Class.forName("sun.misc.Unsafe"), "theUnsafe");
        Object instance = unsafe.get(null);
        Object master = instance.getClass().getMethod("allocateInstance", Class.class).invoke(instance, Master.class);
        _connections = new CopyOnWriteArrayList<>();
        field(Master.class, "_conns").set(master, _connections);
        _previousMaster = field(Master.class, "_master").get(null);
        field(Master.class, "_master").set(null, master);
    }

    @AfterEach
    void tearDown() throws Exception {
        field(Master.class, "_master").set(null, _previousMaster);
    }

    private static User user() {
        return new BeanUser("slow") {
            @Override
            public void commit() {
                // nothing is saved
            }
        };
    }

    private static TrafficBan ban(boolean kickAll) {
        Properties p = new Properties();
        p.setProperty("1.name", "Ban");
        p.setProperty("1.kickall", String.valueOf(kickAll));
        return new TrafficBan(p, 1, "ban");
    }

    private void act(boolean kickAll, boolean isStor, File file, Connection conn) {
        ban(kickAll).doAction(user(), file, isStor, 0, 0, 0, conn, "slave");
    }

    @Test
    void aSlowDownloadNeverDeletesTheFile() {
        for (boolean kickAll : new boolean[]{true, false}) {
            Connection conn = new Connection("slow");
            _connections.clear();
            _connections.add(conn);
            File file = new File();
            act(kickAll, false, file, conn);
            assertEquals(0, file.deleted, "kickall=" + kickAll);
            assertEquals(List.of("reply", "stop"), conn.calls);
        }
    }

    @Test
    void aSlowUploadIsDeletedAsBefore() {
        for (boolean kickAll : new boolean[]{true, false}) {
            Connection conn = new Connection("slow");
            _connections.clear();
            _connections.add(conn);
            File file = new File();
            act(kickAll, true, file, conn);
            assertEquals(1, file.deleted, "kickall=" + kickAll);
            assertEquals(List.of("reply", "abort", "stop"), conn.calls);
        }
    }

    @Test
    void aClientWhichIsNotLoggedInDoesNotStopTheBan() {
        Connection loggingIn = new Connection(null);
        Connection conn = new Connection("slow");
        _connections.add(loggingIn);
        _connections.add(conn);
        act(true, true, new File(), conn);
        assertEquals(List.of(), loggingIn.calls);
        assertEquals(List.of("reply", "abort", "stop"), conn.calls);
    }
}
