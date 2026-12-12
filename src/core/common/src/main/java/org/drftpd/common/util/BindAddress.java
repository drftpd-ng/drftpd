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

package org.drftpd.common.util;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Properties;

/**
 * Reads a bind address setting (master.ip in master.conf, bind.ip in slave.conf).
 * Unset or empty means all interfaces (null). A value that is set but cannot be resolved is an error:
 * falling back to all interfaces would expose the ports the admin meant to restrict.
 */
public final class BindAddress {

    private BindAddress() {
    }

    /**
     * @param p    the configuration
     * @param key  the setting to read, named in the error
     * @param file the configuration file, named in the error
     * @return the address to bind to, or null for all interfaces when the setting is unset or empty
     * @throws IllegalArgumentException when the setting is set but cannot be resolved to an address
     */
    public static InetAddress resolve(Properties p, String key, String file) {
        String value = p.getProperty(key);
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        try {
            return InetAddress.getByName(value.trim());
        } catch (UnknownHostException | IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid " + key + "='" + value + "' in " + file
                    + ": it is not an IP address and cannot be resolved (" + e.getMessage() + "). Refusing to start"
                    + " rather than listening on every interface: fix " + key + ", or comment it out to use all"
                    + " interfaces");
        }
    }
}
