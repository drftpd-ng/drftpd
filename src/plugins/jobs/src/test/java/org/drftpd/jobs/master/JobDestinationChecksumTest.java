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
package org.drftpd.jobs.master;

import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.master.exceptions.SlaveResponseTimeoutException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.protocol.BasicIssuer;
import org.drftpd.master.slavemanagement.DummyRemoteSlave;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.slavemanagement.SlaveManager;
import org.drftpd.master.vfs.FileHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The destination slave already has the file (FileExistsException during a slave2slave transfer) and the job asks
 * for the checksum of that copy. Only a slow answer keeps the copy; every other failure deletes it, as before.
 */
public class JobDestinationChecksumTest {

    private interface Answer {
        long checksum() throws RemoteIOException, SlaveUnavailableException;
    }

    private static class DestSlave extends DummyRemoteSlave {
        final List<String> _deleted = new ArrayList<>();
        final List<Long> _generations = new ArrayList<>();
        Answer _answer = () -> 1L;

        DestSlave() {
            super("dest");
        }

        @Override
        public String fetchIndex() {
            return "00";
        }

        @Override
        public void sendCommand(AsyncCommandArgument rac) {
        }

        @Override
        public long fetchChecksumFromIndex(String index, long generation)
                throws RemoteIOException, SlaveUnavailableException {
            _generations.add(generation);
            return _answer.checksum();
        }

        @Override
        public void simpleDelete(String path) {
            _deleted.add(path);
        }
    }

    private Object _previousIssuer;
    private DestSlave _dest;
    private Job _job;

    private static Field issuerField() throws NoSuchFieldException {
        Field f = SlaveManager.class.getDeclaredField("_basicIssuer");
        f.setAccessible(true);
        return f;
    }

    @BeforeEach
    public void setUp() throws Exception {
        _previousIssuer = issuerField().get(null);
        issuerField().set(null, new BasicIssuer());
        _dest = new DestSlave();
        _job = new Job(new FileHandle("/test/file"), 3, 1, List.of(_dest));
    }

    @AfterEach
    public void tearDown() throws Exception {
        issuerField().set(null, _previousIssuer);
    }

    @Test
    public void checksumAnsweredIsReturned() {
        _dest._answer = () -> 0xCAFEL;

        assertEquals(0xCAFEL, _job.fetchDestinationChecksum(_dest));
        assertTrue(_dest._deleted.isEmpty());
        assertEquals(List.of(_dest.getConnectionGeneration()), _dest._generations);
    }

    @Test
    public void slowAnswerKeepsTheCopy() {
        _dest._answer = () -> {
            throw new RemoteIOException(new SlaveResponseTimeoutException("too slow"));
        };

        assertNull(_job.fetchDestinationChecksum(_dest));
        assertTrue(_dest._deleted.isEmpty(), "A copy on a slow disk may be good: it must not be deleted");
    }

    @Test
    public void ioErrorStillDeletesTheCopy() {
        // unchanged: a real I/O error reading the copy deletes it
        _dest._answer = () -> {
            throw new RemoteIOException(new IOException("read error"));
        };

        assertNull(_job.fetchDestinationChecksum(_dest));
        assertEquals(List.of("/test/file"), _dest._deleted);
    }

    @Test
    public void unavailableSlaveStillDeletesTheCopy() {
        // unchanged: the delete is queued for when the slave is back (simpleDelete)
        _dest._answer = () -> {
            throw new SlaveUnavailableException("offline");
        };

        assertNull(_job.fetchDestinationChecksum(_dest));
        assertEquals(List.of("/test/file"), _dest._deleted);
    }
}
