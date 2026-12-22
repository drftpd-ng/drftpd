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

import org.drftpd.common.util.BindAddressList;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Checks the addresses of the master: the bind addresses in master.conf and pasv_addr in perms.conf.
 * <p>
 * The bind addresses are only read at startup and a wrong one stops the master there, so after a SITE RELOAD this
 * tells whether the next restart would work. pasv_ports needs no check here: a wrong range is refused when perms.conf
 * is loaded.
 */
final class NetworkCheck {

    static final String NAME = "network";

    private static final String FILE = "master.conf";

    private NetworkCheck() {
    }

    /**
     * @param cfg      master.conf
     * @param changed  the bind address keys whose value changed since the master started
     * @param pasvAddr pasv_addr in perms.conf, null when unset
     */
    static List<CheckResult> run(Properties cfg, List<String> changed, String pasvAddr) {
        List<CheckResult> results = new ArrayList<>();
        BindAddressList masterIP = BindAddressList.allInterfaces();
        try {
            masterIP = BindAddressList.resolve(cfg, "master.ip", FILE);
            masterIP.checkBindable(FILE);
            results.add(CheckResult.ok(NAME, "master.ip: " + masterIP.toText()));
        } catch (IllegalArgumentException e) {
            results.add(refused(e));
        }
        for (String key : List.of("master.slave.ip", "master.data.ip")) {
            if (cfg.getProperty(key, "").isBlank()) {
                continue; // same as master.ip
            }
            try {
                BindAddressList role = BindAddressList.resolveRole(cfg, key, FILE, masterIP);
                role.checkBindable(FILE);
                results.add(CheckResult.ok(NAME, key + ": " + role.toText()));
            } catch (IllegalArgumentException e) {
                results.add(refused(e));
            }
        }
        for (String key : changed) {
            results.add(CheckResult.warn(NAME, key + " changed in " + FILE
                    + " since the master started, it is only used after a restart"));
        }
        if (pasvAddr != null) {
            results.add(resolves(NAME, "pasv_addr in perms.conf", pasvAddr));
        }
        return results;
    }

    private static CheckResult refused(IllegalArgumentException e) {
        return CheckResult.fail(NAME, "the next start of the master would fail: " + e.getMessage());
    }

    /** Checks that an address or host name given to clients resolves. */
    static CheckResult resolves(String check, String what, String address) {
        try {
            InetAddress resolved = InetAddress.getByName(address);
            return CheckResult.ok(check, what + ": " + address
                    + (address.equals(resolved.getHostAddress()) ? "" : " (" + resolved.getHostAddress() + ")"));
        } catch (UnknownHostException e) {
            return CheckResult.fail(check, what + ": '" + address + "' can't be resolved");
        }
    }
}
