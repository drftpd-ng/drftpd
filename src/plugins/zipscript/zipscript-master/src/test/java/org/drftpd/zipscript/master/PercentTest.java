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
package org.drftpd.zipscript.master;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PercentTest {

    @Test
    void zeroTotalGivesZero() {
        assertEquals(0, Percent.of(0, 0));
        assertEquals(0, Percent.of(3, 0));
    }

    @Test
    void negativeTotalGivesZero() {
        assertEquals(0, Percent.of(1, -1));
    }

    @Test
    void roundsDown() {
        assertEquals(33, Percent.of(1, 3));
        assertEquals(50, Percent.of(1, 2));
        assertEquals(100, Percent.of(5, 5));
        assertEquals(0, Percent.of(0, 4));
    }

    @Test
    void largeValuesDoNotOverflow() {
        assertEquals(50, Percent.of(Integer.MAX_VALUE / 2 + 1L, Integer.MAX_VALUE));
    }
}
