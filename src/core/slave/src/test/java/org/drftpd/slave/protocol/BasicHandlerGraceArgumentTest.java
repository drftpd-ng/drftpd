/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 3
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.slave.protocol;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BasicHandlerGraceArgumentTest {

    @Test
    void theEighthArgumentIsOptional() {
        assertEquals(0, BasicHandler.graceArgument(new String[]{"I", "0", "1", "*@*", "/f", "0", "0"}));
        assertEquals(5000, BasicHandler.graceArgument(new String[]{"I", "0", "1", "*@*", "/f", "0", "0", "5000"}));
    }
}
