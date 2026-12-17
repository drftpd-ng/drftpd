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

    /** Writes the objects the way RemoteSlave does (write, flush, reset) and reads them back through the filter. */
    private static List<Object> roundTrip(Object... objects) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bos)) {
            for (Object o : objects) {
                out.writeObject(o);
                out.flush();
                out.reset();
            }
        }
        List<Object> read = new ArrayList<>();
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bos.toByteArray()))) {
            in.setObjectInputFilter(new MasterStreamFilter());
            for (int i = 0; i < objects.length; i++) {
                read.add(in.readObject());
            }
        }
        return read;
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

    @Test
    public void tooManyObjectsInOneMessageAreRefused() {
        List<String[]> many = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            String[] part = new String[(int) MasterStreamFilter.MAX_ARRAY_LENGTH];
            for (int j = 0; j < part.length; j++) {
                part[j] = i + "-" + j;
            }
            many.add(part);
        }
        assertRefused(many);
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
