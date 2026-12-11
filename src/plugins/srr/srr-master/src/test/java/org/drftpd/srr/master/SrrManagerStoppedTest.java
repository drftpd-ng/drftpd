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
package org.drftpd.srr.master;

import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * SITE SRR after stopPlugin() used to throw a RejectedExecutionException that SrrCommands did not catch.
 */
public class SrrManagerStoppedTest {

    private static void set(SrrManager manager, String name, Object value) throws Exception {
        Field f = SrrManager.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(manager, value);
    }

    @Test
    public void submitAfterTheWorkerIsShutDownIsAFailedResult() throws Exception {
        SrrManager manager = new SrrManager();
        set(manager, "_config", SrrConfig.parse(new Properties()));
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        executor.shutdownNow();
        set(manager, "_executor", executor);

        Future<BuildResult> future = manager.submitManual(new DirectoryHandle("/SRRSTOP/Rel-GRP"));
        assertEquals(BuildResult.Status.FAILED, future.get(1, TimeUnit.SECONDS).getStatus());
    }

    @Test
    public void submitBeforeStartIsAFailedResult() throws Exception {
        SrrManager manager = new SrrManager();
        set(manager, "_config", SrrConfig.parse(new Properties()));

        Future<BuildResult> future = manager.submitManual(new DirectoryHandle("/SRRSTOP/Rel-GRP"));
        assertEquals(BuildResult.Status.FAILED, future.get(1, TimeUnit.SECONDS).getStatus());
    }
}
