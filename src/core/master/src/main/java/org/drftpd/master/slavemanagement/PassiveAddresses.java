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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.network.InetAddressUtils;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The addresses a slave announces to clients for passive transfers, at most one per address family
 * (docs/rfc/0007-epsv-address-extension.md, open question 4).
 * <ul>
 * <li>{@code pasv_addr}: unchanged. An address or host name; unset, the address the slave connects to the
 * master from. Only its first address is used, as before, whatever family it is. Unset, on a slave that sent
 * its bind.data.ip, the addresses of {@link SlaveDataAddresses} come before the connection address.</li>
 * <li>{@code pasv_addr6}: optional, an IPv6 address literal (no host name, no DNS lookup) for IPv6
 * clients. Deliberately stricter than pasv_addr, which SITE SLAVE SET stores unchecked: it refuses
 * anything else, and addresses no client can connect to (::, multicast, IPv4-mapped, IPv4-compatible
 * and IPv4-translated). A link-local address is accepted, though a remote client can't use it without
 * a zone. A wrong value put in the slave's file by hand is
 * ignored with a warning, which leaves the slave as it was without pasv_addr6.</li>
 * </ul>
 * PASV uses the IPv4 address. EPSV with the EPSV ADDRESS extension uses the address of the family the
 * client asks for, or of the control connection's family when it asks for none, else the other one.
 */
public final class PassiveAddresses {

    private static final Logger logger = LogManager.getLogger(PassiveAddresses.class);

    /** Property name: SITE SLAVE name SET pasv_addr6 address. */
    public static final String PASV_ADDR6 = "pasv_addr6";

    /** Wrong pasv_addr6 values already warned about, so the log doesn't get one line per PASV. */
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

    /** Resolves a host name or literal to its address, like InetAddress.getByName. Replaceable for tests. */
    @FunctionalInterface
    public interface Resolver {
        InetAddress resolve(String host) throws UnknownHostException;
    }

    static final Resolver DNS = InetAddress::getByName;

    private final String _name;
    private final InetAddress _v4;
    private final InetAddress _v6;

    private PassiveAddresses(String name, InetAddress v4, InetAddress v6) {
        _name = name;
        _v4 = v4;
        _v6 = v6;
    }

    /**
     * @param pasvAddr  pasv_addr, or the slave's connection address when pasv_addr is unset; never null
     * @param pasvAddr6 pasv_addr6, or null/blank when unset
     */
    public static PassiveAddresses resolve(String pasvAddr, String pasvAddr6, Resolver resolver) {
        InetAddress v4 = null;
        InetAddress v6 = null;
        try {
            // the same lookup as before: the first address, of either family
            InetAddress first = resolver.resolve(pasvAddr);
            if (first instanceof Inet6Address) {
                v6 = first;
            } else {
                v4 = first;
            }
        } catch (UnknownHostException | SecurityException e) {
            logger.debug("pasv_addr '{}' does not resolve: {}", pasvAddr, e.getMessage());
        }
        InetAddress configured6 = parsePasvAddr6(pasvAddr6);
        if (configured6 != null) {
            v6 = configured6;
        } else if (pasvAddr6 != null && !pasvAddr6.isBlank() && WARNED.add(pasvAddr6)) {
            logger.warn("pasv_addr6 '{}' is not a usable IPv6 address, ignoring it", pasvAddr6);
        }
        return new PassiveAddresses(pasvAddr, v4, v6);
    }

    public static PassiveAddresses resolve(String pasvAddr, String pasvAddr6) {
        return resolve(pasvAddr, pasvAddr6, DNS);
    }

    /**
     * The addresses of a slave without pasv_addr that sent its bind.data.ip. In each family: pasv_addr6 (IPv6 only),
     * else the address of bind.data.ip, else the address the slave connected from.
     * <p>
     * An IPv6 connection address is left out when the slave has no IPv6 address in bind.data.ip: it can't listen
     * there, so IPv6 clients get the IPv4 address. An IPv4 one is kept: PASV then asks the slave, which refuses,
     * and tries another slave, as before.
     *
     * @param connectedFrom the address the slave connected from
     */
    static PassiveAddresses resolve(InetAddress connectedFrom, SlaveDataAddresses data, String pasvAddr6) {
        String name = connectedFrom.getHostAddress();
        PassiveAddresses old = resolve(name, pasvAddr6);
        InetAddress data4 = data.advertised(InetAddressUtils.AF_INET, connectedFrom);
        InetAddress data6 = data.advertised(InetAddressUtils.AF_INET6, connectedFrom);
        InetAddress v6 = old._v6;
        if (parsePasvAddr6(pasvAddr6) == null) {
            if (data6 != null) {
                v6 = data6;
            } else if (data4 != null && !data.hasFamily(InetAddressUtils.AF_INET6)) {
                v6 = null;
            }
        }
        return new PassiveAddresses(name, data4 != null ? data4 : old._v4, v6);
    }

    /**
     * @return the IPv6 address in pasv_addr6, or null when the value is unset or not an IPv6 address literal.
     * Never does a DNS lookup.
     */
    public static InetAddress parsePasvAddr6(String value) {
        InetAddress address = parseIpv6Literal(value);
        return address == null || unusableReason(address) != null ? null : address;
    }

    /** @return the IPv6 address literal in value, usable or not, or null. Never does a DNS lookup. */
    public static InetAddress parseIpv6Literal(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            InetAddress address = InetAddressUtils.parseLiteral(value.trim());
            return address instanceof Inet6Address ? address : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * @return why a client can't connect to this IPv6 address (unspecified, multicast,
     * IPv4-compatible or IPv4-translated), or null when it is usable. Link-local, unique local and global
     * addresses are usable, and so is the loopback address ::1 (as 127.0.0.1 is for pasv_addr),
     * for a client on the same host.
     */
    public static String unusableReason(InetAddress address) {
        if (address.isAnyLocalAddress()) {
            return "the unspecified address";
        }
        if (address.isLoopbackAddress()) {
            // ::1, before the IPv4-compatible check below that would take it for ::0.0.0.1
            return null;
        }
        if (address.isMulticastAddress()) {
            return "a multicast address";
        }
        byte[] b = address.getAddress();
        if (b.length != 16) {
            return null;
        }
        boolean zeros64 = true;
        for (int i = 0; i < 8; i++) {
            zeros64 &= b[i] == 0;
        }
        if (zeros64) {
            // ::a.b.c.d (IPv4-compatible)
            boolean zeros32 = b[8] == 0 && b[9] == 0 && b[10] == 0 && b[11] == 0;
            if (zeros32) {
                return "an IPv4-compatible address (::a.b.c.d)";
            }
            // ::ffff:0:a.b.c.d (IPv4-translated)
            if (b[8] == (byte) 0xff && b[9] == (byte) 0xff && b[10] == 0 && b[11] == 0) {
                return "an IPv4-translated address (::ffff:0:a.b.c.d)";
            }
        }
        return null;
    }

    /** @return the address of the given family ({@link InetAddressUtils#AF_INET} or AF_INET6), or null */
    public InetAddress forFamily(int family) {
        return family == InetAddressUtils.AF_INET6 ? _v6 : _v4;
    }

    /** @return the address of the given family if there is one, else the other one, else null */
    public InetAddress preferring(int family) {
        InetAddress preferred = forFamily(family);
        if (preferred != null) {
            return preferred;
        }
        return forFamily(family == InetAddressUtils.AF_INET6 ? InetAddressUtils.AF_INET : InetAddressUtils.AF_INET6);
    }

    /** @return pasv_addr as configured (or the connection address), for messages when nothing resolves */
    public String name() {
        return _name;
    }

    @Override
    public String toString() {
        return "PassiveAddresses[" + _name + " -> v4=" + _v4 + ", v6=" + _v6 + "]";
    }
}
