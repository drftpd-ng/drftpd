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
package org.drftpd.common.network;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.regex.Pattern;

/**
 * An IPv4 or IPv6 network range in CIDR notation, "address/prefix length" ("10.0.0.0/22",
 * "2001:db8::/48"). Addresses are compared on their first prefix length bits, so the address of the
 * range may have bits set after the prefix: "10.0.1.5/22" is the same range as "10.0.0.0/22".
 */
public class NetworkRange {

    private static final Pattern PREFIX_LENGTH = Pattern.compile("[0-9]{1,3}");

    private final byte[] _address;

    private final int _prefixLength;

    private NetworkRange(byte[] address, int prefixLength) {
        _address = address;
        _prefixLength = prefixLength;
    }

    /**
     * Whether the text is written as a network range, valid or not. Addresses, wildcard masks and
     * host names never contain a '/'.
     */
    public static boolean isRange(String text) {
        return text.indexOf('/') != -1;
    }

    /**
     * Parses "address/prefix length", never doing a DNS lookup.
     *
     * @throws IllegalArgumentException if it isn't a valid range, with a message for the user
     */
    public static NetworkRange parse(String range) {
        int slash = range.indexOf('/');
        if (slash == -1) {
            throw new IllegalArgumentException("Invalid network range " + range
                    + ": expected address/prefix length");
        }
        String literal = range.substring(0, slash);
        InetAddress address;
        try {
            address = InetAddressUtils.parseLiteral(literal);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid network range " + range + ": '" + literal
                    + "' is not an IPv4 or IPv6 address", e);
        }
        if (address instanceof Inet4Address && literal.indexOf(':') != -1) {
            // Java turns ::ffff:a.b.c.d into an IPv4 address, the prefix length would be ambiguous
            throw new IllegalArgumentException("Invalid network range " + range
                    + ": write IPv4-mapped addresses as IPv4");
        }
        String prefix = range.substring(slash + 1);
        int maxLength = address instanceof Inet6Address ? 128 : 32;
        if (!PREFIX_LENGTH.matcher(prefix).matches() || Integer.parseInt(prefix) > maxLength) {
            throw new IllegalArgumentException("Invalid network range " + range
                    + ": the prefix length must be 0 to " + maxLength + " for "
                    + (maxLength == 128 ? "IPv6" : "IPv4"));
        }
        return new NetworkRange(address.getAddress(), Integer.parseInt(prefix));
    }

    public boolean isIPv6() {
        return _address.length == 16;
    }

    public int getPrefixLength() {
        return _prefixLength;
    }

    /**
     * Whether the address is in this range. An IPv4 address is never in an IPv6 range and the other
     * way around.
     */
    public boolean contains(InetAddress address) {
        byte[] other = address.getAddress();
        if (other.length != _address.length) {
            return false;
        }
        int fullBytes = _prefixLength / 8;
        for (int i = 0; i < fullBytes; i++) {
            if (other[i] != _address[i]) {
                return false;
            }
        }
        int remainingBits = _prefixLength % 8;
        if (remainingBits == 0) {
            return true;
        }
        int bitMask = 0xff << (8 - remainingBits) & 0xff;
        return (other[fullBytes] & bitMask) == (_address[fullBytes] & bitMask);
    }
}
