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
package org.drftpd.master.io;

import org.drftpd.common.util.HostMask;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Only DrFTPD's own classes and the JDK types they hold are created from a json file.
 */
public class JsonDataTest {

    private static Object read(String json) {
        return JsonData.read(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), Object.class);
    }

    @Test
    public void drftpdClassesAreCreated() {
        Object o = read("{\"@type\":\"org.drftpd.common.util.HostMask\",\"_hostMask\":\"127.0.0.1\",\"_identMask\":\"*\"}");
        assertInstanceOf(HostMask.class, o);
        assertEquals("*@127.0.0.1", ((HostMask) o).getMask());
    }

    @Test
    public void otherClassesAreReadAsMaps() {
        // A class of the JDK that is not one of the allowed data types: not created, its fields are kept as a map
        Object o = read("{\"@type\":\"java.net.URL\",\"protocol\":\"http\",\"host\":\"example.invalid\"}");
        assertInstanceOf(Map.class, o);
        assertEquals("example.invalid", ((Map<?, ?>) o).get("host"));
        Object nested = read("{\"@type\":\"java.util.ArrayList\",\"@items\":[{\"@type\":\"java.util.Locale\",\"language\":\"fr\"}]}");
        assertInstanceOf(Map.class, ((List<?>) nested).get(0));
    }

    @Test
    public void allowedNames() {
        assertTrue(JsonData.isAllowed("org.drftpd.master.vfs.VirtualFileSystemFile"));
        assertTrue(JsonData.isAllowed("java.util.TreeMap"));
        assertTrue(JsonData.isAllowed("[Lorg.drftpd.tvmaze.master.metadata.TvEpisode;"));
        assertTrue(JsonData.isAllowed("[J"));
        assertFalse(JsonData.isAllowed("java.lang.ProcessBuilder"));
        assertFalse(JsonData.isAllowed("java.net.URL"));
        assertFalse(JsonData.isAllowed("[Ljava.net.URL;"));
        assertFalse(JsonData.isAllowed("org.drftpdx.Evil"));
    }

    @Test
    public void writtenAsDrftpd4ReadsIt() throws Exception {
        List<HostMask> masks = new ArrayList<>();
        masks.add(new HostMask("*@10.0.0.1"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        JsonData.write(out, masks);
        String json = out.toString(StandardCharsets.UTF_8);
        // the class of each element, which json-io 4.14 needs
        assertTrue(json.matches("(?s).*\"@type\":\\s*\"org.drftpd.common.util.HostMask\".*"), json);
        assertEquals(masks.get(0).getMask(), ((HostMask) ((List<?>) read(json)).get(0)).getMask());
    }
}
