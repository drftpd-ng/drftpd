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

import java.util.Timer;

/**
 * Runs a task once after a delay on its own daemon timer, independent of the shared GlobalContext timer. The timer
 * (and so its thread) is cancelled as soon as the task has run, so nothing is left behind.
 */
public final class OneShotTimer {

    private OneShotTimer() {
    }

    /**
     * @param task    the work to run once, exceptions are logged and contained (see {@link SafeTimerTask})
     * @param delayMs delay in milliseconds before the task runs
     * @return the timer, which is cancelled after the task has run (callers may cancel it earlier)
     */
    public static Timer schedule(Runnable task, long delayMs) {
        Timer timer = new Timer("OneShotTimer", true);
        timer.schedule(new SafeTimerTask() {
            @Override
            protected void safeRun() {
                try {
                    task.run();
                } finally {
                    timer.cancel();
                }
            }
        }, delayMs);
        return timer;
    }
}
