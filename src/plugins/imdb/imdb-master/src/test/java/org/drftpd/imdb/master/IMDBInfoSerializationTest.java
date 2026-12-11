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
package org.drftpd.imdb.master;

import org.drftpd.imdb.common.AsyncResponseIMDBInfo;
import org.drftpd.imdb.common.IMDBInfo;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * IMDBInfo travels from slave to master inside AsyncResponseIMDBInfo (Java serialization). Slaves
 * and masters of different versions must still understand each other.
 */
class IMDBInfoSerializationTest {
    /** serialver of the class in ng/5.0 before the source and score fields */
    private static final long PRE_50_UID = 5320735947055369802L;

    @Test
    void serialVersionUIDIsPinned() {
        assertEquals(PRE_50_UID, ObjectStreamClass.lookup(IMDBInfo.class).getSerialVersionUID());
    }

    @Test
    void readsBytesWrittenByThePre50Class() throws Exception {
        // Written by the ng/5.0 IMDBInfo and AsyncResponseIMDBInfo (index "7", The Matrix, tt0133093)
        AsyncResponseIMDBInfo response;
        try (InputStream in = getClass().getResourceAsStream("/imdb-search/async-response-imdbinfo-4.0.ser")) {
            assertNotNull(in);
            response = (AsyncResponseIMDBInfo) new ObjectInputStream(in).readObject();
        }
        assertEquals("7", response.getIndex());
        IMDBInfo info = response.getIMDB();
        assertEquals("release.nfo", info.getNFOFileName());
        assertEquals(305419896L, info.getChecksum());
        assertEquals("tt0133093", info.getImdbId());
        assertEquals("The Matrix", info.getTitle());
        assertEquals(1999, info.getYear());
        assertTrue(info.getMovieFound());
        assertEquals(IMDBInfo.SOURCE_NFO, info.getSource());
        assertNull(info.getScore());
    }

    @Test
    void newFieldsSurviveSerialization() throws Exception {
        IMDBInfo info = new IMDBInfo();
        info.setSource(IMDBInfo.SOURCE_SEARCH);
        info.setScore(95);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(info);
        }
        IMDBInfo read = (IMDBInfo) new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray())).readObject();
        assertTrue(read.isFromSearch());
        assertEquals(95, read.getScore());
        assertFalse(new IMDBInfo().isFromSearch());
    }
}
