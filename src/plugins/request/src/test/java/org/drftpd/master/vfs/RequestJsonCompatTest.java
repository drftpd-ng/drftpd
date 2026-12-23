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
package org.drftpd.master.vfs;

import org.drftpd.request.master.metadata.RequestData;
import org.drftpd.request.master.metadata.RequestEntry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.drftpd.master.vfs.PluginJsonCompat.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Request metadata in VFS files written by DrFTPD 4.x (json-compat fixtures).
 */
public class RequestJsonCompatTest {

    @BeforeAll
    static void setUp() throws Exception {
        setUpVfs();
    }

    @AfterAll
    static void tearDown() throws Exception {
        tearDownVfs();
    }

    @Test
    public void requests() throws Exception {
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) read("/generated/REQUESTS");
        assertEquals("drftpd", dir.getUsername());
        List<RequestEntry> requests = ((RequestData) dir.getPluginMap().get(RequestData.REQUESTS)).getRequests();
        assertEquals(2, requests.size());
        assertEquals("Some.Release-GRP", requests.get(0).getName());
        assertEquals("compatuser", requests.get(0).getUser());
        assertEquals("REQ-", requests.get(0).getPrefix());
        assertEquals(1700000005000L, requests.get(0).getCreationTime());
        assertEquals("REQ-compatuser-Some.Release-GRP", requests.get(0).getDirectoryName());
        assertEquals("Other \u00e9 Release", requests.get(1).getName());
        assertEquals("other", requests.get(1).getUser());
        assertEquals(1700000006000L, requests.get(1).getCreationTime());
        roundTrip(dir);
        VirtualFileSystemDirectory req = (VirtualFileSystemDirectory) read("/generated/REQUESTS/REQ-compatuser-Some.Release-GRP");
        assertEquals("compatuser", req.getUsername());
        roundTrip(req);
    }

    /** The requests directory of the test bed */
    @Test
    public void bedRequests() throws Exception {
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) read("/bed/REQUESTS");
        assertEquals("drftpd", dir.getUsername());
        assertEquals(6375724L, dir.getSize());
        List<RequestEntry> requests = ((RequestData) dir.getPluginMap().get(RequestData.REQUESTS)).getRequests();
        assertEquals(2, requests.size());
        assertEquals("sbr", requests.get(0).getUser());
        assertEquals("sbreqb5452", requests.get(0).getName());
        assertEquals("REQUEST-by.", requests.get(0).getPrefix());
        assertEquals(1796911219L, requests.get(0).getCreationTime());
        assertEquals("sbreqc5452", requests.get(1).getName());
        roundTrip(dir);
    }
}
