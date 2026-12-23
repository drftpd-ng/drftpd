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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.network.InetAddressUtils;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

/**
 * The local addresses of one role (docs/rfc/0008-bind-addresses-per-role.md, phase 2): the FTP listener
 * (master.ip), the slave listener (master.slave.ip), the master's data connections (master.data.ip), the slave's
 * link to the master (bind.master.ip) or the slave's data connections (bind.data.ip).
 * <p>
 * An empty list means all interfaces. A value without a comma is read exactly as in phase 1
 * ({@link BindAddress#resolve} for master.ip and bind.ip, {@link BindAddress#resolveRole} for the role keys).
 * A comma-separated value is a list, parsed strictly: an empty entry, {@code *} in a list, an IPv6 zone id, an entry
 * that can't be resolved or two entries that give the same address stop the process at startup, with an error naming
 * the key, the entry and the file. A host name gives its first address, resolved once.
 */
public final class BindAddressList {

    private static final Logger logger = LogManager.getLogger(BindAddressList.class);

    private static final BindAddressList ALL = new BindAddressList("", "", Collections.emptyList(), false);

    private final String _key;
    private final String _setting;
    private final List<InetAddress> _addresses;
    private final boolean _list;

    private BindAddressList(String key, String setting, List<InetAddress> addresses, boolean list) {
        _key = key;
        _setting = setting;
        _addresses = Collections.unmodifiableList(addresses);
        _list = list;
    }

    /** A list of the given addresses, for tests and callers that already hold resolved addresses. */
    public static BindAddressList of(String key, InetAddress... addresses) {
        List<InetAddress> list = new ArrayList<>();
        for (InetAddress a : addresses) {
            if (a != null) {
                list.add(a);
            }
        }
        return new BindAddressList(key, "", list, list.size() > 1);
    }

    /**
     * Reads master.ip (master.conf) or bind.ip (slave.conf): the process-wide setting.
     * Unset or empty means all interfaces. One value is read as before ({@link BindAddress#resolve}).
     *
     * @throws IllegalArgumentException when the value is invalid; the process refuses to start
     */
    public static BindAddressList resolve(Properties p, String key, String file) {
        String value = p.getProperty(key);
        if (value == null || value.trim().isEmpty()) {
            return new BindAddressList(key, "", Collections.emptyList(), false);
        }
        if (value.indexOf(',') < 0) {
            InetAddress address = BindAddress.resolve(p, key, file);
            return new BindAddressList(key, value.trim(), List.of(address), false);
        }
        return new BindAddressList(key, value.trim(), parseList(key, value, file), true);
    }

    /**
     * Reads a role key (master.slave.ip, master.data.ip, bind.master.ip, bind.data.ip).
     * Unset or empty means {@code fallback}, the process-wide setting; {@code *} means all interfaces.
     * One value is read as before ({@link BindAddress#resolveRole}).
     *
     * @throws IllegalArgumentException when the value is invalid; the process refuses to start
     */
    public static BindAddressList resolveRole(Properties p, String key, String file, BindAddressList fallback) {
        String value = p.getProperty(key);
        if (value == null || value.trim().isEmpty()) {
            return fallback;
        }
        String trimmed = value.trim();
        if (trimmed.equals(BindAddress.ALL_INTERFACES)) {
            return new BindAddressList(key, trimmed, Collections.emptyList(), false);
        }
        if (trimmed.indexOf(',') < 0) {
            InetAddress address = BindAddress.resolveRole(p, key, file, null);
            return new BindAddressList(key, trimmed, List.of(address), false);
        }
        return new BindAddressList(key, trimmed, parseList(key, value, file), true);
    }

    private static List<InetAddress> parseList(String key, String value, String file) {
        String prefix = "Invalid " + key + "='" + value + "' in " + file + ": ";
        String suffix = ". Refusing to start";
        List<InetAddress> addresses = new ArrayList<>();
        List<String> entries = new ArrayList<>();
        for (String raw : value.split(",", -1)) {
            String entry = raw.trim();
            if (entry.isEmpty()) {
                throw new IllegalArgumentException(prefix + "the list has an empty entry, separate the addresses"
                        + " with one comma" + suffix);
            }
            if (entry.equals(BindAddress.ALL_INTERFACES)) {
                throw new IllegalArgumentException(prefix + "'" + BindAddress.ALL_INTERFACES + "' (all interfaces)"
                        + " must stand alone, it can't be mixed with addresses" + suffix);
            }
            if (entry.indexOf('%') >= 0) {
                throw zoneIdRefused(prefix, entry, suffix);
            }
            InetAddress address;
            try {
                address = InetAddress.getByName(entry);
            } catch (UnknownHostException | IllegalArgumentException e) {
                throw new IllegalArgumentException(prefix + "the entry '" + entry + "' is not an IP address and"
                        + " cannot be resolved (" + e.getMessage() + ")" + suffix + " rather than listening on"
                        + " another address");
            }
            if (address instanceof Inet6Address v6 && (v6.getScopeId() != 0 || v6.getScopedInterface() != null)) {
                throw zoneIdRefused(prefix, entry, suffix);
            }
            if (address.isAnyLocalAddress()) {
                // a wildcard address takes the port on every address of its family: the other entries would then
                // fail with an OS bind error instead of this message
                throw new IllegalArgumentException(prefix + "the entry '" + entry + "' is a wildcard address (every"
                        + " interface), it can't be part of a list: use '" + BindAddress.ALL_INTERFACES + "' or leave"
                        + " the key unset for all interfaces, or list the addresses" + suffix);
            }
            int seen = addresses.indexOf(address);
            if (seen >= 0) {
                throw new IllegalArgumentException(prefix + "the entries '" + entries.get(seen) + "' and '" + entry
                        + "' are the same address (" + InetAddressUtils.toShortString(address) + "), list each address"
                        + " once"
                        + suffix);
            }
            addresses.add(address);
            entries.add(entry);
        }
        return addresses;
    }

    private static IllegalArgumentException zoneIdRefused(String prefix, String entry, String suffix) {
        return new IllegalArgumentException(prefix + "the entry '" + entry + "' has an IPv6 zone id (scoped"
                + " addresses such as fe80::1%eth0 are not supported), give a global or unique local address"
                + suffix);
    }

    /** @return true when no address is set: the sockets of this role bind all interfaces, as before */
    public boolean isAllInterfaces() {
        return _addresses.isEmpty();
    }

    /** @return the addresses, in the order of the setting; empty for all interfaces */
    public List<InetAddress> getAddresses() {
        return _addresses;
    }

    /** @return true when the addresses include both an IPv4 and an IPv6 address */
    public boolean hasBothFamilies() {
        boolean v4 = false;
        boolean v6 = false;
        for (InetAddress a : _addresses) {
            if (a instanceof Inet6Address) {
                v6 = true;
            } else {
                v4 = true;
            }
        }
        return v4 && v6;
    }

    /** @return true when the list has an address of the same family (IPv4 or IPv6) as {@code address} */
    public boolean hasFamilyOf(InetAddress address) {
        int family = InetAddressUtils.getAddressFamily(address);
        for (InetAddress a : _addresses) {
            if (serves(a, family)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a socket bound to {@code local} can talk to a peer of {@code family}: it is of that family, or
     * {@code local} is a wildcard address (0.0.0.0 or ::, only possible as a single value), which the JDK binds on
     * both families where the host has them.
     */
    private static boolean serves(InetAddress local, int family) {
        return local.isAnyLocalAddress() || InetAddressUtils.getAddressFamily(local) == family;
    }

    /** @return the first address, or null for all interfaces */
    public InetAddress first() {
        return _addresses.isEmpty() ? null : _addresses.get(0);
    }

    /** @return the key the addresses come from (the role key, or master.ip / bind.ip when it is unset) */
    public String getKey() {
        return _key;
    }

    /** @return the trimmed setting the addresses were read from, "" when unset */
    public String getSetting() {
        return _setting;
    }

    /** @return true when the setting was a comma-separated list (even of one family) */
    public boolean isList() {
        return _list;
    }

    /**
     * The address to bind a socket that serves one connection with {@code peer}: the first address of the
     * peer's family (IPv4 or IPv6). Null when the list is empty (all interfaces, as before) or when the peer is
     * unknown (null), in which case the first address is returned instead.
     *
     * @throws IOException when the list has no address of the peer's family: the connection is refused rather
     *                     than made from an unbound socket. Its message can end up in an FTP reply, so it holds no
     *                     key and no address: those are only logged
     */
    public InetAddress forPeer(InetAddress peer) throws IOException {
        return peer == null ? first() : forFamily(InetAddressUtils.getAddressFamily(peer));
    }

    /**
     * Like {@link #forPeer}, when only the family is known: a slave's passive listener, which the master tells the
     * family of the address it announces to the client (RFC 0008 phase 3).
     *
     * @param wanted {@link InetAddressUtils#AF_INET} or {@link InetAddressUtils#AF_INET6}
     * @return the first address of that family, null when the list is empty (all interfaces)
     * @throws IOException when the list has no address of that family, see {@link #forPeer}
     */
    public InetAddress forFamily(int wanted) throws IOException {
        if (_addresses.isEmpty()) {
            return null;
        }
        for (InetAddress a : _addresses) {
            if (serves(a, wanted)) {
                return a;
            }
        }
        String family = wanted == InetAddressUtils.AF_INET6 ? "IPv6" : "IPv4";
        // the peer is not named: it can be a client, and the master may have to hide its address (hideips)
        logger.warn("No {} address in {} ({}) for an {} connection: it is refused. Add one to {} if such"
                + " connections should work", family, _key, toText(), family, _key);
        throw new IOException("No local " + family + " address for this connection");
    }

    /**
     * The address of a passive listener for a client whose control connection came in on {@code local}: that very
     * address when it is in the list, because it is where the client connects to, else as {@link #forPeer}.
     *
     * @throws IOException when the list has no address of that family
     */
    public InetAddress forControlAddress(InetAddress local) throws IOException {
        return local != null && _addresses.contains(local) ? local : forPeer(local);
    }

    /**
     * Checks at startup that every address can be bound as a source address, with a test bind on an ephemeral
     * port that is closed at once. A listener's own bind already fails at startup; this catches the addresses of
     * outgoing and data connections, which would otherwise fail only at the first transfer. A test bind honours
     * ip_nonlocal_bind, so a virtual IP that isn't up yet still works where the kernel allows it.
     *
     * @param file the configuration file, named in the error
     * @throws IllegalArgumentException when an address can't be bound; the process refuses to start
     */
    public void checkBindable(String file) {
        for (InetAddress a : _addresses) {
            try (Socket s = new Socket()) {
                s.bind(new InetSocketAddress(a, 0));
            } catch (IOException e) {
                throw new IllegalArgumentException("Invalid " + _key + "='" + _setting + "' in " + file + ": the"
                        + " address " + InetAddressUtils.toShortString(a) + " can't be bound on this host ("
                        + e.getMessage() + "). Is it up (a VPN interface may come up later)? Refusing to start");
            }
        }
    }

    /** @return the addresses as text, comma-separated (IPv6 in the short form), or "all interfaces" */
    public String toText() {
        if (_addresses.isEmpty()) {
            return "all interfaces";
        }
        StringBuilder sb = new StringBuilder();
        for (InetAddress a : _addresses) {
            if (!sb.isEmpty()) {
                sb.append(", ");
            }
            sb.append(InetAddressUtils.toShortString(a));
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        return _key + "=" + toText();
    }

    /** the list for all interfaces, used before a setting is resolved */
    public static BindAddressList allInterfaces() {
        return ALL;
    }
}
