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
package org.drftpd.master.commands.nuke;

import org.drftpd.master.commands.nuke.metadata.NukeData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;

import static org.drftpd.master.tests.JsonCompat.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The nuke log (userdata/nukebeans.json) as written by DrFTPD 4.x (json-compat fixtures), read through {@link NukeBeans}.
 */
public class JsonCompatNukeBeansTest {

    private static final File NUKEBEANS = new File("userdata/nukebeans.json");

    @AfterEach
    public void tearDown() throws Exception {
        Files.deleteIfExists(NUKEBEANS.toPath());
        NukeBeans.newInstance();
    }

    private Map<String, NukeData> readAndRoundTrip(String fixture) throws Exception {
        Files.createDirectories(NUKEBEANS.toPath().getParent());
        Files.copy(fixture("nukebeans/" + fixture), NUKEBEANS.toPath(), StandardCopyOption.REPLACE_EXISTING);
        NukeBeans.newInstance();
        Map<String, NukeData> nukes = new HashMap<>(NukeBeans.getNukeBeans().getNukes());
        NukeBeans.getNukeBeans().commit();
        NukeBeans.newInstance();
        assertSameState(nukes, new HashMap<>(NukeBeans.getNukeBeans().getNukes()));
        return nukes;
    }

    @Test
    public void generatedNukeLog() throws Exception {
        Map<String, NukeData> nukes = readAndRoundTrip("generated-nukebeans.json");
        assertEquals(2, nukes.size());
        NukeData nd = nukes.get("/TV/Compat.Nuke-GRP");
        assertEquals("compatuser", nd.getUser());
        assertEquals("/TV/Compat.Nuke-GRP", nd.getPath());
        assertEquals("compat reason", nd.getReason());
        assertEquals(3, nd.getMultiplier());
        assertEquals(9000000015L, nd.getAmount());
        assertEquals(3000000005L, nd.getSize());
        assertEquals(1700000002000L, nd.getTime());
        assertEquals(2, nd.getNukees().size());
        assertTyped(3000000000L, nd.getNukees().get("compatuser"));
        assertTyped(5L, nd.getNukees().get("compatbeanuser"));
        assertEquals(2, NukeBeans.getNukeeList(nd).size());
        NukeData empty = nukes.get("/MP3/Other.Nuke");
        assertEquals("dupe", empty.getReason());
        assertTrue(empty.getNukees().isEmpty());
    }

    /** The real nuke log of the test bed */
    @Test
    public void bedNukeLog() throws Exception {
        Map<String, NukeData> nukes = readAndRoundTrip("bed-nukebeans.json");
        assertEquals(1, nukes.size());
        NukeData nd = nukes.get("/TV/V9.Nuke-GRP");
        assertEquals("drftpd", nd.getUser());
        assertEquals("w9test", nd.getReason());
        assertEquals(1, nd.getMultiplier());
        assertEquals(300054L, nd.getSize());
        assertEquals(1795884810525L, nd.getTime());
        assertTyped(300054L, nd.getNukees().get("drftpd"));
    }
}
