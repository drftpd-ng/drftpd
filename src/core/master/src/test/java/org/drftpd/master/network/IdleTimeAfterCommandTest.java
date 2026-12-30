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
package org.drftpd.master.network;

import org.drftpd.master.util.FtpRequest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The idle time of a connection starts when a command ends, not when it starts: a transfer can take longer than
 * the idle limit.
 */
class IdleTimeAfterCommandTest {

    private static final long LONG_AGO = System.currentTimeMillis() - 3600 * 1000L;

    private static class Connection extends BaseFtpConnection {
        private final RuntimeException _failure;

        Connection(RuntimeException failure) {
            _failure = failure;
        }

        @Override
        protected void executeFtpCommand(FtpRequest request) {
            // the command was started an hour ago
            _lastActive = LONG_AGO;
            if (_failure != null) {
                throw _failure;
            }
        }
    }

    private static boolean activeNow(BaseFtpConnection conn) {
        return System.currentTimeMillis() - conn.getLastActive() < 60 * 1000L;
    }

    @Test
    void theEndOfACommandCounts() {
        BaseFtpConnection conn = new Connection(null);
        conn.new CommandThread(new FtpRequest("RETR big.rar"), conn).run();
        assertTrue(activeNow(conn));
    }

    @Test
    void theEndOfAFailedCommandCountsToo() {
        BaseFtpConnection conn = new Connection(new IllegalStateException("test"));
        Runnable command = conn.new CommandThread(new FtpRequest("RETR big.rar"), conn);
        assertThrows(IllegalStateException.class, command::run);
        assertTrue(activeNow(conn));
    }
}
