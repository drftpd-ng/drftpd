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

import org.drftpd.common.slave.SystemInfo;
import org.drftpd.slave.network.AsyncResponseSystemInfo;
import org.junit.jupiter.api.Test;

import java.io.*;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class SlaveHandshakeFilterTest {

    private static byte[] serialize(Object... objects) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            for (Object o : objects) {
                out.writeObject(o);
            }
        }
        return bytes.toByteArray();
    }

    private static ObjectInputStream open(SlaveHandshakeFilter filter, byte[] data) throws IOException {
        ObjectInputStream in = new ObjectInputStream(filter.limit(new BufferedInputStream(new ByteArrayInputStream(data))));
        in.setObjectInputFilter(filter);
        return in;
    }

    @Test
    public void testSlaveNameAccepted() throws Exception {
        ObjectInputStream in = open(new SlaveHandshakeFilter(), serialize("slave1"));
        assertEquals("slave1", RemoteSlave.getSlaveNameFromObjectInput(in));
    }

    @Test
    public void testCollectionRejected() throws Exception {
        HashSet<String> set = new HashSet<>();
        set.add("slave1");
        ObjectInputStream in = open(new SlaveHandshakeFilter(), serialize(set));
        assertThrows(InvalidClassException.class, in::readObject);
    }

    @Test
    public void testArrayRejected() throws Exception {
        ObjectInputStream in = open(new SlaveHandshakeFilter(), serialize((Object) new String[]{"slave1"}));
        assertThrows(InvalidClassException.class, in::readObject);
    }

    @Test
    public void testNestedObjectRejected() throws Exception {
        List<Object> nested = new ArrayList<>();
        nested.add(new ArrayList<>(List.of("slave1")));
        ObjectInputStream in = open(new SlaveHandshakeFilter(), serialize(nested));
        assertThrows(InvalidClassException.class, in::readObject);
    }

    @Test
    public void testOversizedNameRejected() throws Exception {
        // Plain Strings never reach an ObjectInputFilter, the size is capped by the stream instead
        String name = "x".repeat((int) SlaveHandshakeFilter.MAX_HANDSHAKE_BYTES + 1);
        ObjectInputStream in = open(new SlaveHandshakeFilter(), serialize(name));
        IOException e = assertThrows(IOException.class, in::readObject);
        assertTrue(e.getMessage().contains("before authentication"));
    }

    @Test
    public void testObjectsAcceptedAfterAuthentication() throws Exception {
        HashSet<String> set = new HashSet<>();
        set.add("protocol");
        String large = "x".repeat(10000);
        SlaveHandshakeFilter filter = new SlaveHandshakeFilter();
        ObjectInputStream in = open(filter, serialize("slave1", set, large));
        assertEquals("slave1", RemoteSlave.getSlaveNameFromObjectInput(in));
        filter.authenticated();
        assertEquals(set, in.readObject());
        assertEquals(large, in.readObject());
    }

    @Test
    public void testSlaveReplyRejectedBeforeAuthentication() throws Exception {
        AsyncResponseSystemInfo reply = new AsyncResponseSystemInfo("1",
                SystemInfo.collect("test", List.of(System.getProperty("java.io.tmpdir"))));
        ObjectInputStream in = open(new SlaveHandshakeFilter(), serialize(reply));
        assertThrows(InvalidClassException.class, in::readObject);
    }

    @Test
    public void testSlaveReplyAcceptedAfterAuthentication() throws Exception {
        AsyncResponseSystemInfo reply = new AsyncResponseSystemInfo("1",
                SystemInfo.collect("test", List.of(System.getProperty("java.io.tmpdir"))));
        SlaveHandshakeFilter filter = new SlaveHandshakeFilter();
        ObjectInputStream in = open(filter, serialize("slave1", reply));
        assertEquals("slave1", RemoteSlave.getSlaveNameFromObjectInput(in));
        filter.authenticated();
        AsyncResponseSystemInfo read = (AsyncResponseSystemInfo) in.readObject();
        assertEquals("1", read.getIndex());
        assertEquals(1, read.getSystemInfo().getRoots().size());
        assertEquals("test", read.getSystemInfo().getDrftpdVersion());
    }
}
