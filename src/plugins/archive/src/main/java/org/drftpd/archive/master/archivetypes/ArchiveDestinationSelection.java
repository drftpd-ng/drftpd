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
package org.drftpd.archive.master.archivetypes;

import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.slavemanagement.RemoteSlave;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Picks the destinations of the "most free" archive types from the configured slave pool only.
 * <p>
 * Ranking all slaves first and filtering to the pool afterwards can return fewer slaves than
 * requested (or none) when slaves outside the pool have more free space.
 */
final class ArchiveDestinationSelection {
    private ArchiveDestinationSelection() {
    }

    /**
     * @param pool     the configured destination slaves
     * @param excluded slaves that must not be selected
     * @param count    how many slaves to select at most
     * @return up to count slaves of the pool with the most free space; offline slaves are skipped,
     * equal free space is resolved by slave name
     */
    static Set<RemoteSlave> mostFree(Collection<RemoteSlave> pool, Set<RemoteSlave> excluded, int count) {
        List<Map.Entry<RemoteSlave, Long>> available = new ArrayList<>();
        for (RemoteSlave slave : pool) {
            if (excluded.contains(slave)) {
                continue;
            }
            try {
                available.add(Map.entry(slave, slave.getSlaveStatusAvailable().getDiskSpaceAvailable()));
            } catch (SlaveUnavailableException e) {
                // offline: not a candidate this cycle
            }
        }
        available.sort(Comparator.<Map.Entry<RemoteSlave, Long>, Long>comparing(Map.Entry::getValue).reversed()
                .thenComparing(e -> e.getKey().getName()));
        Set<RemoteSlave> result = new LinkedHashSet<>();
        for (Map.Entry<RemoteSlave, Long> entry : available) {
            if (result.size() >= count) {
                break;
            }
            result.add(entry.getKey());
        }
        return result;
    }
}
