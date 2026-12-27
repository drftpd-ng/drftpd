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
package org.drftpd.master.slavemanagement;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Nuking a directory aborts the transfers in it, not those in another one whose name starts the same.
 */
class TransfersInDirectoryTest {

    @Test
    void transfersInTheDirectoryMatch() {
        assertTrue(SlaveManager.isInDirectory("/GAMES/Rel/a.rar", "/GAMES/Rel"));
        assertTrue(SlaveManager.isInDirectory("/GAMES/Rel/CD1/a.rar", "/GAMES/Rel"));
        assertTrue(SlaveManager.isInDirectory("/GAMES/Rel", "/GAMES/Rel"));
        assertTrue(SlaveManager.isInDirectory("/games/rel/a.rar", "/GAMES/Rel"));
        assertTrue(SlaveManager.isInDirectory("/GAMES/Rel/a.rar", "/"));
    }

    @Test
    void anotherReleaseWithTheSameStartDoesNot() {
        assertFalse(SlaveManager.isInDirectory("/GAMES/Rel-Other/a.rar", "/GAMES/Rel"));
        assertFalse(SlaveManager.isInDirectory("/GAMES/Rel2", "/GAMES/Rel"));
        assertFalse(SlaveManager.isInDirectory("/GAMES/a.rar", "/GAMES/Rel"));
    }
}
