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

import org.drftpd.common.network.InetAddressUtils;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Lists of bind addresses, docs/rfc/0008-bind-addresses-per-role.md phase 2.
 */
class BindAddressListTest {

    private static Properties props(String key, String value) {
        Properties p = new Properties();
        if (value != null) {
            p.setProperty(key, value);
        }
        return p;
    }

    private static BindAddressList base(String value) {
        return BindAddressList.resolve(props("master.ip", value), "master.ip", "master.conf");
    }

    private static BindAddressList role(String value, BindAddressList fallback) {
        return BindAddressList.resolveRole(props("master.data.ip", value), "master.data.ip", "master.conf", fallback);
    }

    private static InetAddress ip(String literal) throws Exception {
        return InetAddress.getByName(literal);
    }

    private static IllegalArgumentException refusedBase(String value) {
        return assertThrows(IllegalArgumentException.class, () -> base(value), value);
    }

    private static IllegalArgumentException refusedRole(String value) {
        return assertThrows(IllegalArgumentException.class, () -> role(value, base(null)), value);
    }

    // One value, or none, is read exactly as in phase 1

    @Test
    void unsetOrEmptyBaseKeyIsAllInterfaces() {
        for (String v : new String[]{null, "", "  "}) {
            BindAddressList l = base(v);
            assertTrue(l.isAllInterfaces(), String.valueOf(v));
            assertNull(l.first());
            assertEquals("all interfaces", l.toText());
        }
    }

    @Test
    void singleBaseValueIsTheSameAsPhase1() throws Exception {
        for (String v : new String[]{"127.0.0.1", " ::1 ", "localhost", "0.0.0.0", "fe80::1%1"}) {
            Properties p = props("master.ip", v);
            assertEquals(List.of(BindAddress.resolve(p, "master.ip", "master.conf")),
                    BindAddressList.resolve(p, "master.ip", "master.conf").getAddresses(), v);
            assertFalse(BindAddressList.resolve(p, "master.ip", "master.conf").isList(), v);
        }
    }

    @Test
    void singleBaseValueErrorIsTheSameAsPhase1() {
        Properties p = props("master.ip", "no.such.host.invalid");
        IllegalArgumentException phase1 = assertThrows(IllegalArgumentException.class,
                () -> BindAddress.resolve(p, "master.ip", "master.conf"));
        IllegalArgumentException now = assertThrows(IllegalArgumentException.class,
                () -> BindAddressList.resolve(p, "master.ip", "master.conf"));
        assertEquals(phase1.getMessage(), now.getMessage());
    }

    @Test
    void singleRoleValueIsTheSameAsPhase1() throws Exception {
        for (String v : new String[]{"127.0.0.1", "::1", "localhost", "::ffff:10.8.0.1"}) {
            Properties p = props("master.data.ip", v);
            assertEquals(List.of(BindAddress.resolveRole(p, "master.data.ip", "master.conf", null)),
                    BindAddressList.resolveRole(p, "master.data.ip", "master.conf", base(null)).getAddresses(), v);
        }
        // a zone id stays refused in a role key, with the phase 1 message
        Properties p = props("master.data.ip", "fe80::1%eth0");
        IllegalArgumentException phase1 = assertThrows(IllegalArgumentException.class,
                () -> BindAddress.resolveRole(p, "master.data.ip", "master.conf", null));
        IllegalArgumentException now = assertThrows(IllegalArgumentException.class,
                () -> BindAddressList.resolveRole(p, "master.data.ip", "master.conf", base(null)));
        assertEquals(phase1.getMessage(), now.getMessage());
    }

    @Test
    void unsetRoleIsTheFallbackItself() {
        BindAddressList fallback = base("127.0.0.1");
        assertSame(fallback, role(null, fallback));
        assertSame(fallback, role("", fallback));
        assertSame(fallback, role("   ", fallback));
    }

    @Test
    void starRoleIsAllInterfacesWhateverTheFallback() {
        BindAddressList l = role(" * ", base("127.0.0.1,::1"));
        assertTrue(l.isAllInterfaces());
        assertEquals("master.data.ip", l.getKey());
    }

    // Lists

    @Test
    void listKeepsTheOrderAndTrimsEntries() throws Exception {
        BindAddressList l = base(" 127.0.0.1 , ::1 ");
        assertEquals(List.of(ip("127.0.0.1"), ip("::1")), l.getAddresses());
        assertEquals(ip("127.0.0.1"), l.first());
        assertTrue(l.isList());
        assertEquals("127.0.0.1, ::1", l.toText());
        assertEquals("127.0.0.1,::1", base("127.0.0.1,::1").getSetting());
    }

    @Test
    void roleListOverridesTheFallback() throws Exception {
        BindAddressList l = role("::1,127.0.0.1", base("127.0.0.2"));
        assertEquals(List.of(ip("::1"), ip("127.0.0.1")), l.getAddresses());
        assertEquals("master.data.ip", l.getKey());
    }

    @Test
    void listOfOneHostNameEntryUsesItsFirstAddress() throws Exception {
        assertEquals(List.of(ip("localhost"), ip("10.0.0.1")), base("localhost,10.0.0.1").getAddresses());
    }

    @Test
    void emptyEntryIsRefused() {
        for (String v : new String[]{"127.0.0.1,,::1", "127.0.0.1,", ",127.0.0.1", "127.0.0.1, ,::1"}) {
            IllegalArgumentException e = refusedBase(v);
            assertTrue(e.getMessage().contains("master.ip='" + v + "' in master.conf"), e.getMessage());
            assertTrue(e.getMessage().contains("empty entry"), e.getMessage());
        }
        IllegalArgumentException e = refusedRole("127.0.0.1,");
        assertTrue(e.getMessage().contains("master.data.ip='127.0.0.1,'"), e.getMessage());
    }

    @Test
    void starMixedWithAddressesIsRefused() {
        for (String v : new String[]{"*,127.0.0.1", "127.0.0.1, *"}) {
            IllegalArgumentException e = refusedRole(v);
            assertTrue(e.getMessage().contains("master.data.ip='" + v + "' in master.conf"), e.getMessage());
            assertTrue(e.getMessage().contains("must stand alone"), e.getMessage());
            refusedBase(v);
        }
    }

    @Test
    void duplicatesAreRefusedNamingBothEntries() {
        IllegalArgumentException e = refusedBase("127.0.0.1,::1,127.0.0.1");
        assertTrue(e.getMessage().contains("'127.0.0.1' and '127.0.0.1'"), e.getMessage());
        // the same address written twice in two forms
        e = refusedRole("::1, 0:0:0:0:0:0:0:1");
        assertTrue(e.getMessage().contains("master.data.ip="), e.getMessage());
        assertTrue(e.getMessage().contains("'::1' and '0:0:0:0:0:0:0:1'"), e.getMessage());
        e = refusedRole("10.8.0.1, ::ffff:10.8.0.1");
        assertTrue(e.getMessage().contains("same address"), e.getMessage());
    }

    @Test
    void zoneIdsAreRefusedInAList() {
        // also in master.ip / bind.ip, which accept a zone id in a single value as before
        for (String v : new String[]{"127.0.0.1,fe80::1%eth0", "fe80::1%1,::1"}) {
            IllegalArgumentException e = refusedBase(v);
            assertTrue(e.getMessage().contains("master.ip='" + v + "' in master.conf"), e.getMessage());
            assertTrue(e.getMessage().contains("zone id"), e.getMessage());
            refusedRole(v);
        }
    }

    @Test
    void badEntryIsRefusedNamingKeyEntryAndFile() {
        IllegalArgumentException e = refusedBase("127.0.0.1, no.such.host.invalid");
        assertTrue(e.getMessage().contains("master.ip='127.0.0.1, no.such.host.invalid' in master.conf"), e.getMessage());
        assertTrue(e.getMessage().contains("entry 'no.such.host.invalid'"), e.getMessage());
        assertTrue(e.getMessage().contains("Refusing to start"), e.getMessage());
        e = refusedRole("300.1.1.1,::1");
        assertTrue(e.getMessage().contains("entry '300.1.1.1'"), e.getMessage());
    }

    // Choice of the address for one connection

    @Test
    void peerGetsTheFirstAddressOfItsFamily() throws Exception {
        BindAddressList l = base("10.0.0.1, ::1, 127.0.0.1, fd00::1");
        assertEquals(ip("10.0.0.1"), l.forPeer(ip("192.0.2.7")));
        assertEquals(ip("::1"), l.forPeer(ip("2001:db8::7")));
        // an IPv4-mapped IPv6 peer is an IPv4 peer
        assertEquals(ip("10.0.0.1"), l.forPeer(ip("::ffff:192.0.2.7")));
        // unknown peer: the first address
        assertEquals(ip("10.0.0.1"), l.forPeer(null));
    }

    @Test
    void aPassiveListenerUsesTheControlConnectionsOwnAddress() throws Exception {
        BindAddressList l = base("127.0.0.1, 127.0.0.2, ::1");
        // the client logged in on the second IPv4 address: PASV and EPSV send it back there
        assertEquals(ip("127.0.0.2"), l.forControlAddress(ip("127.0.0.2")));
        assertEquals(ip("::1"), l.forControlAddress(ip("::1")));
        assertEquals(ip("127.0.0.1"), l.forControlAddress(ip("192.0.2.7")));
        assertEquals(ip("127.0.0.1"), l.forControlAddress(null));
        assertNull(base(null).forControlAddress(ip("127.0.0.2")));
        assertThrows(IOException.class, () -> base("::1").forControlAddress(ip("127.0.0.1")));
    }

    @Test
    void allInterfacesBindsNothingForAnyPeer() throws Exception {
        assertNull(base(null).forPeer(ip("192.0.2.7")));
        assertNull(base(null).forPeer(ip("2001:db8::7")));
        assertNull(role("*", base("127.0.0.1")).forPeer(ip("2001:db8::7")));
    }

    @Test
    void noAddressOfThePeersFamilyIsRefusedNotUnbound() throws Exception {
        BindAddressList l = role("127.0.0.1,127.0.0.2", base(null));
        IOException e = assertThrows(IOException.class, () -> l.forPeer(ip("2001:db8::7")));
        // the text can reach an FTP client: no key, no address
        assertEquals("No local IPv6 address for this connection", e.getMessage());
        // one address works the same way: a peer of the other family is refused with a clear message
        IOException e4 = assertThrows(IOException.class, () -> base("::1").forPeer(ip("192.0.2.7")));
        assertEquals("No local IPv4 address for this connection", e4.getMessage());
    }

    // Test bind at startup

    @Test
    void loopbackAddressesAreBindable() {
        base("127.0.0.1").checkBindable("master.conf");
        base(null).checkBindable("master.conf");
    }

    @Test
    void addressNotOnThisHostIsRefusedNamingTheKey() {
        // TEST-NET-1 (RFC 5737): valid, but not up on this host
        BindAddressList l = role("127.0.0.1,192.0.2.1", base(null));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> l.checkBindable("master.conf"));
        assertTrue(e.getMessage().contains("master.data.ip='127.0.0.1,192.0.2.1' in master.conf"), e.getMessage());
        assertTrue(e.getMessage().contains("192.0.2.1 can't be bound"), e.getMessage());
    }

    @Test
    void ofSkipsNullAndKeepsOrder() throws Exception {
        assertTrue(BindAddressList.of("master.ip", (InetAddress) null).isAllInterfaces());
        assertEquals(List.of(ip("::1")), BindAddressList.of("master.ip", ip("::1")).getAddresses());
    }

    @Test
    void wildcardAddressIsRefusedInAList() {
        for (String v : new String[]{"0.0.0.0,127.0.0.1", "127.0.0.1, ::", "::1, 0:0:0:0:0:0:0:0"}) {
            IllegalArgumentException e = refusedRole(v);
            assertTrue(e.getMessage().contains("master.data.ip='" + v + "' in master.conf"), e.getMessage());
            assertTrue(e.getMessage().contains("wildcard address"), e.getMessage());
            refusedBase(v);
        }
    }

    @Test
    void wildcardAddressAloneIsReadAsBefore() throws Exception {
        // one value is read as in phase 1, a list is not involved
        assertEquals(List.of(ip("0.0.0.0")), base("0.0.0.0").getAddresses());
        assertFalse(base("0.0.0.0").isList());
        // bound on both families by the JDK: it serves IPv6 peers too, as before lists existed
        assertEquals(ip("0.0.0.0"), base("0.0.0.0").forPeer(ip("2001:db8::7")));
        assertEquals(ip("0.0.0.0"), base("0.0.0.0").forPeer(ip("192.0.2.7")));
        assertEquals(ip("::"), base("::").forPeer(ip("192.0.2.7")));
        assertEquals(ip("0.0.0.0"), base("0.0.0.0").forControlAddress(ip("2001:db8::7")));
    }

    @Test
    void hasBothFamiliesOnlyForAMixedList() throws Exception {
        assertTrue(base("127.0.0.1, ::1").hasBothFamilies());
        assertTrue(base("::1,127.0.0.1").hasBothFamilies());
        assertFalse(base("127.0.0.1, 127.0.0.2").hasBothFamilies());
        assertFalse(base("::1").hasBothFamilies());
        assertFalse(base(null).hasBothFamilies());
    }

    @Test
    void forFamilyGivesTheFirstAddressOfThatFamilyOrRefuses() throws Exception {
        BindAddressList mixed = base("127.0.0.1, ::1, 127.0.0.2");
        assertEquals(ip("127.0.0.1"), mixed.forFamily(InetAddressUtils.AF_INET));
        assertEquals(ip("::1"), mixed.forFamily(InetAddressUtils.AF_INET6));
        assertNull(base(null).forFamily(InetAddressUtils.AF_INET6));
        assertEquals(ip("0.0.0.0"), base("0.0.0.0").forFamily(InetAddressUtils.AF_INET6));
        IOException e = assertThrows(IOException.class,
                () -> base("127.0.0.1").forFamily(InetAddressUtils.AF_INET6));
        assertEquals("No local IPv6 address for this connection", e.getMessage());
    }
}
