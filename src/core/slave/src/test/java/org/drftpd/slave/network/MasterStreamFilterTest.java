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
package org.drftpd.slave.network;

import org.drftpd.common.network.AsyncCommand;
import org.drftpd.common.network.AsyncCommandArgument;
import org.junit.jupiter.api.Test;

import java.io.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the slave accepts from the master connection: everything the master sends, nothing else.
 */
public class MasterStreamFilterTest {

    /** A command subclass the master never sends: refused, it could carry its own readObject or fields. */
    static class PluginCommand extends AsyncCommandArgument {
        PluginCommand() {
            super("01", "pluginCommand", new String[]{"a", "b"});
        }
    }

    static class NotProtocol implements Serializable {
        String value = "x";
    }

    /** Writes the objects the way RemoteSlave does: one message each, write, flush, reset. */
    private static byte[] write(Object... objects) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bos)) {
            for (Object o : objects) {
                out.writeObject(o);
                out.flush();
                out.reset();
            }
        }
        return bos.toByteArray();
    }

    /** Writes the objects like the master and reads them back like the slave: install, then one readMessage each. */
    private static List<Object> roundTrip(Object... objects) throws Exception {
        List<Object> read = new ArrayList<>();
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(write(objects)))) {
            MasterStreamFilter filter = MasterStreamFilter.install(in);
            for (int i = 0; i < objects.length; i++) {
                read.add(filter.readMessage(in));
            }
        }
        return read;
    }

    /** A command like the ones the master sends, with a few arguments: nine objects. */
    private static AsyncCommandArgument smallCommand(int i) {
        return new AsyncCommandArgument(Integer.toHexString(i), "remerge",
                new String[]{"/dir/" + i, "false", "0", "0", "false"});
    }

    private static void assertRefused(Object o) {
        assertThrows(InvalidClassException.class, () -> roundTrip(o), String.valueOf(o.getClass()));
    }

    @Test
    public void everythingTheMasterSendsIsAccepted() throws Exception {
        // the handshake list, as MasterProtocolCentral builds it
        List<String> protocols = Collections.unmodifiableList(new ArrayList<>(List.of("BasicProtocol", "SrrProtocol")));
        List<Object> read = roundTrip(
                protocols,
                new AsyncCommandArgument("", "error", "Connection refused"),
                new AsyncCommandArgument("0a", "checksum", "/path/file.rar"),
                new AsyncCommandArgument("0b", "remerge", new String[]{"/dir", "false", "0", "0", "false"}),
                new AsyncCommand("0c", "ping"),
                new AsyncCommandArgument("0d", "listen", new String[]{}));
        assertEquals(protocols, read.get(0));
        assertEquals("Connection refused", ((AsyncCommandArgument) read.get(1)).getArgs());
        assertEquals("/path/file.rar", ((AsyncCommandArgument) read.get(2)).getArgs());
        assertEquals(5, ((AsyncCommandArgument) read.get(3)).getArgsArray().length);
        assertEquals("ping", ((AsyncCommand) read.get(4)).getName());
        assertEquals(0, ((AsyncCommandArgument) read.get(5)).getArgsArray().length);
    }

    @Test
    public void anEmptyHandshakeListAndAPlainArrayListAreAccepted() throws Exception {
        assertEquals(List.of(), roundTrip(Collections.unmodifiableList(new ArrayList<String>())).get(0));
        assertEquals(List.of("x"), roundTrip(new ArrayList<>(List.of("x"))).get(0));
    }

    @Test
    public void otherClassesAreRefused() {
        assertRefused(new HashMap<>(Map.of("a", "b")));
        assertRefused(new HashSet<>(Set.of("a")));
        assertRefused(new PriorityQueue<>(List.of("a")));
        assertRefused(Integer.valueOf(1));
        assertRefused(new NotProtocol());
        assertRefused(new java.util.Date());
        assertRefused(new PluginCommand());
        // allowed container, refused content
        assertRefused(new ArrayList<>(List.of(new NotProtocol())));
    }

    @Test
    public void deepNestingIsRefused() {
        List<Object> deep = new ArrayList<>();
        List<Object> current = deep;
        for (int i = 0; i < 20; i++) {
            List<Object> next = new ArrayList<>();
            current.add(next);
            current = next;
        }
        assertRefused(deep);
    }

    /** One message of about 50,000 objects, well over MAX_REFERENCES, in arrays that are each within the limit. */
    private static List<String[]> tooManyObjects() {
        List<String[]> many = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            String[] part = new String[(int) MasterStreamFilter.MAX_ARRAY_LENGTH];
            for (int j = 0; j < part.length; j++) {
                part[j] = i + "-" + j;
            }
            many.add(part);
        }
        return many;
    }

    @Test
    public void tooManyObjectsInOneMessageAreRefused() {
        assertRefused(tooManyObjects());
    }

    @Test
    public void theObjectLimitCountsEachMessageNotTheConnection() throws Exception {
        // many small messages, far more objects in total than MAX_REFERENCES: a long-lived connection
        int messages = 8_000;
        Object[] commands = new Object[messages];
        for (int i = 0; i < messages; i++) {
            commands[i] = smallCommand(i);
        }
        // read like the slave, with a second filter (as a JVM-wide one would be merged) that records the
        // stream's own object count, to show this test does go past MAX_REFERENCES in total
        long[] streamCount = {0};
        ObjectInputFilter recorder = info -> {
            streamCount[0] = Math.max(streamCount[0], info.references());
            return ObjectInputFilter.Status.UNDECIDED;
        };
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(write(commands)))) {
            MasterStreamFilter filter = new MasterStreamFilter();
            in.setObjectInputFilter(ObjectInputFilter.merge(filter, recorder));
            for (int i = 0; i < messages; i++) {
                AsyncCommandArgument read = (AsyncCommandArgument) filter.readMessage(in);
                assertEquals("/dir/" + i, read.getArgsArray()[0]);
            }
        }
        assertTrue(streamCount[0] > 2 * MasterStreamFilter.MAX_REFERENCES,
                "the stream carried only " + streamCount[0] + " objects");
    }

    @Test
    public void tooManyObjectsInOneMessageAreRefusedAfterManySmallOnes() throws Exception {
        int messages = 3_000;
        Object[] all = new Object[messages + 1];
        for (int i = 0; i < messages; i++) {
            all[i] = smallCommand(i);
        }
        all[messages] = tooManyObjects();
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(write(all)))) {
            MasterStreamFilter filter = MasterStreamFilter.install(in);
            for (int i = 0; i < messages; i++) {
                assertNotNull(filter.readMessage(in));
            }
            assertThrows(InvalidClassException.class, () -> filter.readMessage(in));
        }
    }

    @Test
    public void aJvmWideFilterCanOnlyRefuseMore() {
        ObjectInputFilter global = ObjectInputFilter.Config.createFilter("!java.lang.String;*");
        ObjectInputFilter merged = ObjectInputFilter.merge(new MasterStreamFilter(), global);
        ObjectInputFilter allowAll = ObjectInputFilter.Config.createFilter("*");
        ObjectInputFilter mergedAllowAll = ObjectInputFilter.merge(new MasterStreamFilter(), allowAll);
        assertEquals(ObjectInputFilter.Status.REJECTED, merged.checkInput(info(String.class)));
        assertEquals(ObjectInputFilter.Status.REJECTED, mergedAllowAll.checkInput(info(HashMap.class)));
        assertEquals(ObjectInputFilter.Status.ALLOWED, mergedAllowAll.checkInput(info(String.class)));
    }

    private static ObjectInputFilter.FilterInfo info(Class<?> clazz) {
        return new ObjectInputFilter.FilterInfo() {
            public Class<?> serialClass() { return clazz; }
            public long arrayLength() { return -1; }
            public long depth() { return 1; }
            public long references() { return 1; }
            public long streamBytes() { return 0; }
        };
    }

    @Test
    public void anUnknownClassEndsTheReadToo() throws Exception {
        // a class the slave does not have: written under a name no classpath holds
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bos)) {
            out.writeObject(new NotProtocol());
        }
        byte[] bytes = bos.toByteArray();
        String from = NotProtocol.class.getName();
        String to = from.substring(0, from.length() - 3) + "Zzz";
        byte[] f = from.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] t = to.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int at = indexOf(bytes, f);
        assertTrue(at > 0);
        System.arraycopy(t, 0, bytes, at, t.length);
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
            in.setObjectInputFilter(new MasterStreamFilter());
            assertThrows(ClassNotFoundException.class, in::readObject);
        }
    }

    private static int indexOf(byte[] data, byte[] pattern) {
        outer:
        for (int i = 0; i <= data.length - pattern.length; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    @Test
    public void hugeArraysAreRefused() {
        String[] big = new String[(int) MasterStreamFilter.MAX_ARRAY_LENGTH + 1];
        Arrays.fill(big, "");
        assertRefused(new AsyncCommandArgument("01", "x", big));
    }
}
