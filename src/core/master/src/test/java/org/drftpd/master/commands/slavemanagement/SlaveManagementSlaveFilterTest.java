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
package org.drftpd.master.commands.slavemanagement;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which slaves SITE SLAVES lists for a given argument.
 */
public class SlaveManagementSlaveFilterTest {

    @Test
    public void unchangedCases() {
        // no argument: default.slave.output, else all
        assertEquals("all", SlaveManagement.slaveFilter(null, null));
        assertEquals("eu", SlaveManagement.slaveFilter(null, "eu"));
        // a name prefix wins over default.slave.output and is lowercased
        assertEquals("slave1", SlaveManagement.slaveFilter("SLAVE1", "eu"));
        assertEquals("all", SlaveManagement.slaveFilter("all", "eu"));
    }

    @Test
    public void moreListsTheSameSlavesAsNoArgument() {
        // used to be the prefix "more", which matched no slave
        assertEquals("all", SlaveManagement.slaveFilter("more", null));
        assertEquals("all", SlaveManagement.slaveFilter("MORE", null));
        assertEquals("eu", SlaveManagement.slaveFilter("more", "eu"));
    }
}
