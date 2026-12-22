/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */
package org.drftpd.master.slavemanagement;

import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.tests.DummySlaveManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.Date;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A slave deleted with SITE DELSLAVE must stay deleted: a write after the file was removed (the hourly reset, the
 * last online time set when the slave is disconnected) would bring it back at the next start.
 */
public class DeletedSlaveFileTest {

    @TempDir
    Path _dir;

    @Test
    public void testDeletedSlaveIsNotWrittenAgain() {
        DummySlaveManager slaveManager = new DummySlaveManager() {
            @Override
            protected File getSlaveFile(String slaveName) {
                return _dir.resolve(slaveName + ".json").toFile();
            }
        };
        DummyGlobalContext gctx = new DummyGlobalContext();
        gctx.setSlaveManager(slaveManager);
        RemoteSlave slave = new RemoteSlave("slave1");
        HashMap<String, RemoteSlave> slaves = new HashMap<>();
        slaves.put("slave1", slave);
        slaveManager.setSlaves(slaves);
        File file = slaveManager.getSlaveFile("slave1");

        slaveManager.resetHour(new Date());
        assertTrue(file.exists(), "a slave that is not deleted is written");

        assertTrue(slave.deleteFile(file));
        // still in the slave manager's map, as in the middle of delSlave()
        slaveManager.resetHour(new Date());
        slave.setProperty("lastOnline", "1");
        assertFalse(file.exists(), "the deleted slave came back");

        // the same name can be added again
        RemoteSlave again = new RemoteSlave("slave1");
        again.commit();
        assertTrue(file.exists());
    }
}
