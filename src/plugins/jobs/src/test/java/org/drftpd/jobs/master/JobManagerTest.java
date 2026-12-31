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
package org.drftpd.jobs.master;

import org.drftpd.master.slavemanagement.RemoteSlave;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A job must not copy a file to a slave that is remerging: the remerge can process a listing taken during the copy.
 */
public class JobManagerTest {

    @Test
    public void remergingSlavesAreNotDestinations() {
        RemoteSlave remerging = new RemoteSlave("jobRemerging");
        RemoteSlave online = new RemoteSlave("jobOnline");
        remerging.setRemerging(true);

        assertEquals(List.of(online), JobManager.withoutRemergingSlaves(List.of(remerging, online)));
    }

    /** Characterization: without a remerge every destination slave is kept, as before. */
    @Test
    public void slavesNotRemergingAreKept() {
        RemoteSlave first = new RemoteSlave("jobFirst");
        RemoteSlave second = new RemoteSlave("jobSecond");
        second.setRemerging(true);
        second.setRemerging(false);

        assertEquals(List.of(first, second), JobManager.withoutRemergingSlaves(List.of(first, second)));
    }
}
