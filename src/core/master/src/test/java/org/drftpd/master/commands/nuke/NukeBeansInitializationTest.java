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

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The nuke registry must be fully loaded before other threads can obtain it.
 * Based on a test in Speedmod88's fork (f2516acab).
 */
class NukeBeansInitializationTest {

    @Test
    void readersWaitForRegistryInitialization() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        Future<NukeBeans> reader;
        try {
            // While the class lock is held, as it is during newInstance(), a reader must wait.
            synchronized (NukeBeans.class) {
                reader = executor.submit(() -> {
                    started.countDown();
                    return NukeBeans.getNukeBeans();
                });
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> reader.get(100, TimeUnit.MILLISECONDS));
                NukeBeans.newInstance();
            }
            assertNotNull(reader.get(5, TimeUnit.SECONDS).getNukes());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentReloadsNeverExposeUnloadedRegistries() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            ArrayList<Callable<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                final boolean reload = i % 4 == 0;
                tasks.add(() -> {
                    if (reload) {
                        NukeBeans.newInstance();
                    }
                    NukeBeans beans = NukeBeans.getNukeBeans();
                    assertNotNull(beans.getNukes());
                    assertDoesNotThrow(() -> beans.findPath("/initialization-regression-test"));
                    return null;
                });
            }
            for (Future<Void> result : executor.invokeAll(tasks, 10, TimeUnit.SECONDS)) {
                result.get();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void emptyRegistryBehaviourIsUnchanged() {
        NukeBeans.newInstance();
        NukeBeans beans = NukeBeans.getNukeBeans();
        assertSame(beans, NukeBeans.getNukeBeans());
        assertTrue(beans.getNukes().isEmpty());
        assertNull(beans.findPath("/nothing"));
    }
}
