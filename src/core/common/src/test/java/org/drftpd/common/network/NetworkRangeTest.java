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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class NetworkRangeTest {

    private static boolean contains(String range, String literal) {
        return NetworkRange.parse(range).contains(InetAddressUtils.parseLiteral(literal));
    }

    @Test
    public void testIPv4() {
        assertTrue(contains("10.0.0.0/22", "10.0.0.0"));
        assertTrue(contains("10.0.0.0/22", "10.0.3.255"));
        assertFalse(contains("10.0.0.0/22", "10.0.4.0"));
        assertFalse(contains("10.0.0.0/22", "9.255.255.255"));
        assertTrue(contains("192.168.1.0/24", "192.168.1.255"));
        assertFalse(contains("192.168.1.0/24", "192.168.2.0"));
        assertTrue(contains("192.0.2.128/25", "192.0.2.128"));
        assertFalse(contains("192.0.2.128/25", "192.0.2.127"));
        assertTrue(contains("192.0.2.4/31", "192.0.2.5"));
        assertFalse(contains("192.0.2.4/31", "192.0.2.6"));
    }

    @Test
    public void testIPv6() {
        assertTrue(contains("2001:db8::/48", "2001:db8::1"));
        assertTrue(contains("2001:db8::/48", "2001:db8:0:ffff:ffff:ffff:ffff:ffff"));
        assertFalse(contains("2001:db8::/48", "2001:db8:1::"));
        assertTrue(contains("2001:db8:1:200::/56", "2001:db8:1:200::"));
        assertTrue(contains("2001:db8:1:200::/56", "2001:db8:1:2ff:ffff:ffff:ffff:ffff"));
        assertFalse(contains("2001:db8:1:200::/56", "2001:db8:1:300::"));
        assertFalse(contains("2001:db8:1:200::/56", "2001:db8:1:1ff:ffff:ffff:ffff:ffff"));
        assertTrue(contains("2001:db8::8/125", "2001:db8::f"));
        assertFalse(contains("2001:db8::8/125", "2001:db8::10"));
    }

    @Test
    public void testShortestAndLongestPrefix() {
        assertTrue(contains("0.0.0.0/0", "255.255.255.255"));
        assertTrue(contains("::/0", "ffff::1"));
        assertTrue(contains("192.0.2.1/32", "192.0.2.1"));
        assertFalse(contains("192.0.2.1/32", "192.0.2.0"));
        assertTrue(contains("::1/128", "::1"));
        assertFalse(contains("::1/128", "::"));
    }

    @Test
    public void testFamiliesDontMix() {
        assertFalse(contains("0.0.0.0/0", "::1"));
        assertFalse(contains("::/0", "192.0.2.1"));
    }

    @Test
    public void testBitsAfterThePrefixAreIgnored() {
        assertTrue(contains("10.0.1.5/22", "10.0.3.1"));
        assertTrue(contains("2001:db8::5/64", "2001:db8::9"));
    }

    @Test
    public void testInvalid() {
        for (String range : new String[]{"10.0.0.0", "10.0.0.0/", "10.0.0.0/33", "10.0.0.0/-1", "10.0.0.0/+8",
                "10.0.0.0/8/8", "10.0.0.0/255.0.0.0", "10.0.0.0/9999999999", "10.0.0/8", "10.0.0.256/8",
                "10.0.0.*/24", "/24", "example.com/24", "2001:db8::/129", "2001:db8:::/48", "2001:db8:*/48",
                "fe80::1%eth0/64", "::ffff:10.0.0.0/104"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> NetworkRange.parse(range), range);
            assertTrue(e.getMessage().startsWith("Invalid network range " + range), e.getMessage());
        }
    }
}
