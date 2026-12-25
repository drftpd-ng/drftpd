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
package org.drftpd.master.commands.doctor;

import org.drftpd.common.util.Bytes;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.slavemanagement.PasvAddrWarning;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.slavemanagement.SlaveStatus;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

/**
 * Checks the slaves with what the master already knows about them; nothing is sent to a slave.
 */
final class SlaveCheck {

    static final String NAME = "slaves";

    private SlaveCheck() {
    }

    static List<CheckResult> run(List<RemoteSlave> slaves) {
        if (slaves.isEmpty()) {
            return List.of(CheckResult.warn(NAME, "no slave is defined, add one with SITE ADDSLAVE"));
        }
        List<CheckResult> results = new ArrayList<>();
        for (RemoteSlave slave : slaves) {
            results.add(state(slave));
            CheckResult address = passiveAddress(slave);
            if (address != null) {
                results.add(address);
            }
        }
        return results;
    }

    private static CheckResult state(RemoteSlave slave) {
        String name = slave.getName();
        if (!slave.isOnline()) {
            return CheckResult.fail(NAME, name + " is offline");
        }
        if (!slave.isAvailable()) {
            return CheckResult.warn(NAME, name + " is online but not used for transfers yet"
                    + (slave.isRemerging() ? ", its remerge is running" : ""));
        }
        SlaveStatus status;
        try {
            status = slave.getSlaveStatus();
        } catch (SlaveUnavailableException e) {
            // it went offline since the check above
            return CheckResult.fail(NAME, name + " is offline");
        }
        if (status.getDiskSpaceCapacity() <= 0) {
            return CheckResult.fail(NAME, name + " reports no disk space, are its roots mounted?");
        }
        if (status.getDiskSpaceAvailable() <= 0) {
            return CheckResult.warn(NAME, name + " is full");
        }
        return CheckResult.ok(NAME, name + " is online, " + Bytes.formatBytes(status.getDiskSpaceAvailable())
                + " free of " + Bytes.formatBytes(status.getDiskSpaceCapacity()));
    }

    /** @return a problem with the address clients get for passive transfers, or null */
    private static CheckResult passiveAddress(RemoteSlave slave) {
        String pasvAddr = slave.getProperty(PasvAddrWarning.PASV_ADDR, null);
        if (pasvAddr != null) {
            CheckResult result = NetworkCheck.resolves(NAME, slave.getName() + " pasv_addr", pasvAddr);
            return result.level() == CheckResult.Level.OK ? null : result;
        }
        if (!slave.isOnline()) {
            return null;
        }
        try {
            // an address literal, so nothing is looked up. Shorter than PasvAddrWarning.warning(), for IRC
            String address = slave.getDefaultPassiveAddress();
            String kind = PasvAddrWarning.nonPublicKind(InetAddress.ofLiteral(address));
            return kind == null ? null : CheckResult.warn(NAME, slave.getName() + " has no pasv_addr, clients are given "
                    + address + " (" + kind + "). If they can't reach it: SITE SLAVE " + slave.getName()
                    + " SET pasv_addr <address>, else set it to " + address + " to silence this");
        } catch (IllegalArgumentException e) {
            return null; // "N/A", it went offline since
        }
    }
}
