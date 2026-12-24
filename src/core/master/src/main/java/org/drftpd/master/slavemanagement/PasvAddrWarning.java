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
import java.util.Arrays;

/**
 * A slave without {@code pasv_addr} is advertised to clients at an address of its bind.data.ip
 * ({@link SlaveDataAddresses}), or at the address it connected to the master from
 * ({@link RemoteSlave#getPASVIP()}). When that address is private (for example because the slave link goes
 * over a VPN, see master.slave.ip), clients outside that network are told to connect to an address they
 * can't reach, and nothing else says why passive transfers fail.
 * <p>
 * When such a slave connects, the master logs a warning naming the slave, the address clients will be
 * given and the command that fixes it (docs/rfc/0008-bind-addresses-per-role.md, phase 1). It is only
 * logged, once per connect: sites whose clients really are on that network can ignore it, or silence it by
 * setting pasv_addr.
 */
public final class PasvAddrWarning {

    private static final Logger logger = LogManager.getLogger(PasvAddrWarning.class);

    /** The slave property that sets the address advertised to clients for passive transfers. */
    public static final String PASV_ADDR = "pasv_addr";

    /** Source of the advertised address, as shown by SITE SLAVE: pasv_addr is set. */
    public static final String SOURCE_PASV_ADDR = "pasv_addr";

    /** Source of the advertised address, as shown by SITE SLAVE: pasv_addr is unset. */
    public static final String SOURCE_CONNECTED_FROM = "address the slave connected from";

    /** Source of the advertised address, as shown by SITE SLAVE: pasv_addr is unset, the slave sent its bind.data.ip. */
    public static final String SOURCE_DATA_ADDRESS = "bind.data.ip of the slave";

    private PasvAddrWarning() {
    }

    /**
     * Where the address advertised to clients comes from, the same rule as {@link RemoteSlave#getPASVIP()}:
     * pasv_addr when it is set (whatever its value), else the address the slave connected from.
     *
     * @param pasvAddr the slave's pasv_addr property, null when unset
     */
    public static String advertisedAddressSource(String pasvAddr) {
        return pasvAddr != null ? SOURCE_PASV_ADDR : SOURCE_CONNECTED_FROM;
    }

    /**
     * Classifies an address that clients on the internet can't connect to.
     *
     * @return "private" (10/8, 172.16/12, 192.168/16, IPv6 unique local fc00::/7 and the deprecated site-local
     * fec0::/10), "loopback" (127/8, ::1), "link-local" (169.254/16, fe80::/10) or "shared" (100.64.0.0/10,
     * used by carrier-grade NAT and some VPNs), or null for any other address (taken as public).
     * An IPv4-mapped IPv6 address (::ffff:a.b.c.d) is classified as its IPv4 address.
     */
    public static String nonPublicKind(InetAddress address) {
        if (address == null) {
            return null;
        }
        InetAddress a = unmapIPv4(address);
        if (a.isLoopbackAddress()) {
            return "loopback";
        }
        if (a.isLinkLocalAddress()) {
            return "link-local";
        }
        if (a.isSiteLocalAddress()) {
            return "private";
        }
        byte[] b = a.getAddress();
        if (a instanceof Inet6Address) {
            // unique local addresses, fc00::/7
            return (b[0] & 0xfe) == 0xfc ? "private" : null;
        }
        // shared address space, 100.64.0.0/10 (RFC 6598): 100.64.0.0 to 100.127.255.255
        if ((b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64) {
            return "shared";
        }
        return null;
    }

    /** An IPv4-mapped IPv6 address as its IPv4 address; any other address unchanged. */
    static InetAddress unmapIPv4(InetAddress address) {
        if (!(address instanceof Inet6Address)) {
            return address;
        }
        byte[] b = address.getAddress();
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return address;
            }
        }
        if ((b[10] & 0xff) != 0xff || (b[11] & 0xff) != 0xff) {
            return address;
        }
        try {
            return InetAddress.getByAddress(Arrays.copyOfRange(b, 12, 16));
        } catch (UnknownHostException e) {
            // not possible for 4 bytes
            return address;
        }
    }

    /**
     * Decides whether a slave that just connected deserves the warning.
     *
     * @param slaveName     the slave's name
     * @param pasvAddr      the slave's pasv_addr property, null when unset
     * @param connectedFrom the address the slave connected from
     * @return the warning to log, or null when pasv_addr is set or the address is public
     */
    public static String warning(String slaveName, String pasvAddr, InetAddress connectedFrom) {
        if (pasvAddr != null || connectedFrom == null) {
            return null;
        }
        String kind = nonPublicKind(connectedFrom);
        if (kind == null) {
            return null;
        }
        // what getPASVIP() returns, so the log shows exactly what clients are given
        String advertised = connectedFrom.getHostAddress();
        return "Slave " + slaveName + " has no pasv_addr: clients are given the address it connected from, "
                + advertised + ", for passive transfers. That is a " + kind + " address, clients outside that"
                + " network can't connect to it. If they need to, set the slave's public address with: SITE SLAVE "
                + slaveName + " SET " + PASV_ADDR + " <address>. If your clients are on that network, set "
                + PASV_ADDR + " to " + advertised + " to silence this warning";
    }

    /**
     * The same warning for an address that comes from the slave's bind.data.ip.
     *
     * @param advertised the address of bind.data.ip that clients are given
     * @return the warning to log, or null when the address is public
     */
    static String dataAddressWarning(String slaveName, InetAddress advertised) {
        String kind = nonPublicKind(advertised);
        if (kind == null) {
            return null;
        }
        String address = InetAddressUtils.toShortString(advertised);
        String key = advertised instanceof Inet6Address ? PassiveAddresses.PASV_ADDR6 : PASV_ADDR;
        return "Slave " + slaveName + " has no " + key + ": clients are given an address of its bind.data.ip, "
                + address + ", for passive transfers. That is a " + kind + " address, clients outside that"
                + " network can't connect to it. If they need to, set the slave's public address with: SITE SLAVE "
                + slaveName + " SET " + key + " <address>. If your clients are on that network, set " + key + " to "
                + address + " to silence this warning";
    }

    /**
     * Logs the warning when {@link #warning(String, String, InetAddress)} says so. Called once each time a
     * slave connects. Never throws: it must not stop the slave from connecting.
     */
    public static void logIfNeeded(String slaveName, String pasvAddr, InetAddress connectedFrom) {
        try {
            String warning = warning(slaveName, pasvAddr, connectedFrom);
            if (warning != null) {
                logger.warn(warning);
            }
        } catch (RuntimeException e) {
            logger.debug("Could not check the pasv_addr of slave {}", slaveName, e);
        }
    }
}
