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
package org.drftpd.master.commands.usermanagement.ipsecurity;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class IpSecurityManagerTest {

    @Test
    public void testFullAddressesFixAllGroups() {
        assertEquals(8, IpSecurityManager.getIPv6FixedGroups("2001:db8::1"));
        assertEquals(8, IpSecurityManager.getIPv6FixedGroups("::1"));
        assertEquals(8, IpSecurityManager.getIPv6FixedGroups("0:0:0:0:0:0:0:1"));
    }

    @Test
    public void testPrefixes() {
        assertEquals(4, IpSecurityManager.getIPv6FixedGroups("2001:db8:1:2:*"));
        assertEquals(2, IpSecurityManager.getIPv6FixedGroups("2001:db8:*"));
        assertEquals(7, IpSecurityManager.getIPv6FixedGroups("1:2:3:4:5:6:7:*"));
    }

    @Test
    public void testInvalidMasks() {
        // "::" before the "*" makes the number of groups ambiguous
        assertEquals(-1, IpSecurityManager.getIPv6FixedGroups("2001:db8::*"));
        // Only a trailing "*" is allowed
        assertEquals(-1, IpSecurityManager.getIPv6FixedGroups("2001:*:1:2:*"));
        assertEquals(-1, IpSecurityManager.getIPv6FixedGroups("2001:db8:1:2?"));
        assertEquals(-1, IpSecurityManager.getIPv6FixedGroups("*"));
        assertEquals(-1, IpSecurityManager.getIPv6FixedGroups("1:2:3:4:5:6:7:8:*"));
        assertEquals(-1, IpSecurityManager.getIPv6FixedGroups("2001:xyz:*"));
        // IPv4 is handled by the ipsecurity rules
        assertEquals(-1, IpSecurityManager.getIPv6FixedGroups("192.0.2.1"));
    }

    @Test
    public void testIPv6Ranges() {
        assertEquals(4, IpSecurityManager.getIPv6FixedGroups("2001:db8:1:2::/64"));
        // A /56 doesn't fix the whole fourth group
        assertEquals(3, IpSecurityManager.getIPv6FixedGroups("2001:db8:1:200::/56"));
        assertEquals(3, IpSecurityManager.getIPv6FixedGroups("2001:db8:1::/63"));
        assertEquals(8, IpSecurityManager.getIPv6FixedGroups("::1/128"));
        assertEquals(0, IpSecurityManager.getIPv6FixedGroups("::/0"));
        assertEquals(-1, IpSecurityManager.getIPv6FixedGroups("2001:db8::/129"));
        assertEquals(-1, IpSecurityManager.getIPv6FixedGroups("::ffff:10.0.0.0/104"));
    }

    @Test
    public void testIPv4Ranges() {
        assertTrue(IpSecurityManager.checkIPv4Range("10.0.0.0/24", "X.X.X.*", 0));
        assertFalse(IpSecurityManager.checkIPv4Range("10.0.0.0/23", "X.X.X.*", 0));
        assertTrue(IpSecurityManager.checkIPv4Range("10.0.0.0/16", "X.X.*.*", 0));
        assertFalse(IpSecurityManager.checkIPv4Range("10.0.0.0/15", "X.X.*.*", 0));
        assertFalse(IpSecurityManager.checkIPv4Range("10.0.0.0/31", "*.X.X.X", 0));
        assertTrue(IpSecurityManager.checkIPv4Range("10.0.0.1/32", "*.X.X.X", 0));
        assertTrue(IpSecurityManager.checkIPv4Range("0.0.0.0/0", "*.*.*.*", 0));
        assertFalse(IpSecurityManager.checkIPv4Range("10.0.0.0/33", "*.*.*.*", 0));
        assertFalse(IpSecurityManager.checkIPv4Range("10.0.0.0/32", "X.X.X", 0));
        // A host name rule must not let a range through
        assertFalse(IpSecurityManager.checkIPv4Range("0.0.0.0/0", "*.*.X.X", 1));
    }

    /** The rules as shipped in ipsecurity.conf.dist, for a mask of a new user. */
    @Test
    public void testShippedRules() throws Exception {
        IpSecurityManager manager = new IpSecurityManager();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                getClass().getResourceAsStream("/master/config/ipsecurity.conf.dist"), StandardCharsets.UTF_8))) {
            manager.loadConf(reader);
        }
        assertTrue(manager.checkIP("*", "10.0.0.0/24", 1, null));
        assertFalse(manager.checkIP("*", "10.0.0.0/22", 1, null));
        assertTrue(manager.checkIP("ident", "10.0.0.0/22", 1, null));
        assertFalse(manager.checkIP("ident", "0.0.0.0/0", 1, null));
        assertFalse(manager.checkIP("*", "10.0.0.0/24", 3, null));
        assertTrue(manager.checkIP("*", "2001:db8:1:2::/64", 1, null));
        assertFalse(manager.checkIP("*", "2001:db8:1:200::/56", 1, null));
        // Other masks as before
        assertTrue(manager.checkIP("*", "10.0.0.*", 1, null));
        assertFalse(manager.checkIP("*", "10.0.*.*", 1, null));
        assertTrue(manager.checkIP("ident", "*.isp.example.com", 1, null));
        assertTrue(manager.checkIP("*", "2001:db8:1:2:*", 1, null));

        String forms = manager.outputConfs(null);
        assertTrue(forms.contains("*@X.X.X.* (or an IPv4 network range, /24 to /32)"), forms);
        assertTrue(forms.contains("or a network range, /64 to /128)"), forms);
    }
}
