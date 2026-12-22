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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class NukeMultiplierTest {

    @Test
    public void zeroAndPositiveMultipliersAreAccepted() {
        assertEquals(0, NukeUtils.parseMultiplier("0"));
        assertEquals(1, NukeUtils.parseMultiplier("1"));
        assertEquals(3, NukeUtils.parseMultiplier("3"));
    }

    @Test
    public void negativeMultiplierIsRejected() {
        assertThrows(NumberFormatException.class, () -> NukeUtils.parseMultiplier("-1"));
        assertThrows(NumberFormatException.class, () -> NukeUtils.parseMultiplier("-100"));
    }

    @Test
    public void garbageIsRejected() {
        assertThrows(NumberFormatException.class, () -> NukeUtils.parseMultiplier("abc"));
        assertThrows(NumberFormatException.class, () -> NukeUtils.parseMultiplier(""));
    }

    @Test
    public void zeroMultiplierStillMeansNoPenalty() {
        assertEquals(0L, NukeUtils.calculateNukedAmount(1000, 3f, 0));
    }
}
