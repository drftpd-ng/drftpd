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

import org.drftpd.master.GlobalContext;
import org.drftpd.master.cron.TimeManager;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.tests.DummySlaveManager;
import org.junit.jupiter.api.Test;

import java.time.ZonedDateTime;
import java.time.ZoneId;
import java.lang.reflect.Field;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The slave manager installed by GlobalContext must get the time events, or the counters of the slaves (and the
 * monthlytraffic filter that reads them) are never reset.
 */
public class SlaveManagerTimeEventsTest {

    /** A slave that is not written to disk. */
    private static class MemorySlave extends RemoteSlave {
        MemorySlave() {
            super("slave1");
        }

        @Override
        public void commit() {
        }
    }

    private static class TestContext extends DummyGlobalContext {
        void install(SlaveManager slaveManager) {
            registerSlaveManager(slaveManager);
        }
    }

    @Test
    public void testSlaveCountersAreResetByTheTimeManager() throws Exception {
        TestContext gctx = new TestContext();
        // Not a date in the past: its timer would start at once and do the resets of all hours since then
        // in the background, while this test checks the counters
        TimeManager timeManager = new TimeManager();
        Field f = GlobalContext.class.getDeclaredField("_timeManager");
        f.setAccessible(true);
        f.set(gctx, timeManager);

        RemoteSlave slave = new MemorySlave();
        HashMap<String, RemoteSlave> slaves = new HashMap<>();
        slaves.put(slave.getName(), slave);
        DummySlaveManager slaveManager = new DummySlaveManager();
        slaveManager.setSlaves(slaves);
        gctx.install(slaveManager);

        slave.updateDownloadedBytes(200L);

        // Thursday 15 January 2026
        timeManager.doReset(ZonedDateTime.of(2026, 1, 15, 0, 0, 0, 0, ZoneId.systemDefault()));
        assertEquals(0L, slave.getDownloadedBytesDay());
        assertEquals(200L, slave.getDownloadedBytesWeek());
        assertEquals(200L, slave.getDownloadedBytesMonth());

        // 1 February 2026
        timeManager.doReset(ZonedDateTime.of(2026, 2, 1, 0, 0, 0, 0, ZoneId.systemDefault()));
        assertEquals(0L, slave.getDownloadedBytesMonth());
        assertEquals(200L, slave.getDownloadedBytes());
    }
}
