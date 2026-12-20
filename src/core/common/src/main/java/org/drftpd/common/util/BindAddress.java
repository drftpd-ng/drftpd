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

import java.net.Inet6Address;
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

    /** The value of a role key (for example master.slave.ip) that explicitly means all interfaces. */
    public static final String ALL_INTERFACES = "*";

    /**
     * Reads a role bind address (master.slave.ip in master.conf): the address of one kind of socket, which
     * defaults to the process-wide setting (master.ip).
     * <ul>
     * <li>unset or empty: {@code fallback}, the address of the process-wide setting (null for all interfaces)</li>
     * <li>{@code *}: all interfaces (null), whatever the process-wide setting is</li>
     * <li>an IP address or a host name: resolved like {@link #resolve(Properties, String, String)}</li>
     * </ul>
     * Only one address is accepted for now: a comma-separated list is refused rather than half applied. An IPv6
     * zone id ({@code fe80::1%eth0}) is refused too: a scoped (link-local) address is not supported.
     *
     * @param p        the configuration
     * @param key      the setting to read, named in the error
     * @param file     the configuration file, named in the error
     * @param fallback the address to use when the setting is unset or empty, null for all interfaces
     * @return the address to bind to, or null for all interfaces
     * @throws IllegalArgumentException when the setting is a list, has an IPv6 zone id, or is set but cannot be
     *                                  resolved
     */
    public static InetAddress resolveRole(Properties p, String key, String file, InetAddress fallback) {
        String value = p.getProperty(key);
        if (value == null || value.trim().isEmpty()) {
            return fallback;
        }
        String trimmed = value.trim();
        if (trimmed.equals(ALL_INTERFACES)) {
            return null;
        }
        if (trimmed.contains(",")) {
            throw new IllegalArgumentException("Invalid " + key + "='" + value + "' in " + file
                    + ": lists of addresses are not supported yet, give one IP address or host name, or '"
                    + ALL_INTERFACES + "' for all interfaces. Refusing to start");
        }
        if (trimmed.indexOf('%') >= 0) {
            throw zoneIdRefused(key, value, file);
        }
        InetAddress address;
        try {
            address = InetAddress.getByName(trimmed);
        } catch (UnknownHostException | IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid " + key + "='" + value + "' in " + file
                    + ": it is not an IP address and cannot be resolved (" + e.getMessage() + "). Refusing to start"
                    + " rather than listening on another address: fix " + key + ", comment it out to use the"
                    + " default, or set it to '" + ALL_INTERFACES + "' for all interfaces");
        }
        if (address instanceof Inet6Address v6 && (v6.getScopeId() != 0 || v6.getScopedInterface() != null)) {
            throw zoneIdRefused(key, value, file);
        }
        return address;
    }

    private static IllegalArgumentException zoneIdRefused(String key, String value, String file) {
        return new IllegalArgumentException("Invalid " + key + "='" + value + "' in " + file
                + ": IPv6 zone ids (scoped addresses such as fe80::1%eth0) are not supported, give a global or"
                + " unique local address, or '" + ALL_INTERFACES + "' for all interfaces. Refusing to start");
    }
}
