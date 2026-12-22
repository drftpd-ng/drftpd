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
package org.drftpd.master.cron;

import org.junit.jupiter.api.Test;

import java.util.Timer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class OneShotTimerTest {

    private static boolean threadGone(String name) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            boolean found = Thread.getAllStackTraces().keySet().stream()
                    .anyMatch(t -> t.isAlive() && t.getName().equals(name));
            if (!found) {
                return true;
            }
            Thread.sleep(50);
        }
        return false;
    }

    @Test
    public void taskRunsOnceAfterDelayAndTimerIsCancelled() throws Exception {
        CountDownLatch ran = new CountDownLatch(1);
        long start = System.nanoTime();
        Timer timer = OneShotTimer.schedule(ran::countDown, 200);
        assertTrue(ran.await(5, TimeUnit.SECONDS));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 150, "must honour the delay");
        // the timer was cancelled: scheduling on it again fails
        assertTrue(threadGone("OneShotTimer"), "timer thread must end after the task ran");
        assertThrows(IllegalStateException.class, () -> timer.schedule(new java.util.TimerTask() {
            public void run() {
            }
        }, 1));
    }

    @Test
    public void timerIsCancelledEvenWhenTheTaskThrows() throws Exception {
        CountDownLatch ran = new CountDownLatch(1);
        OneShotTimer.schedule(() -> {
            ran.countDown();
            throw new IllegalStateException("boom");
        }, 0);
        assertTrue(ran.await(5, TimeUnit.SECONDS));
        assertTrue(threadGone("OneShotTimer"));
    }
}
