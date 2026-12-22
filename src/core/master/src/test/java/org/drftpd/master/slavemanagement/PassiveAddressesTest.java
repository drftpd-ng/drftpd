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

import org.drftpd.common.network.InetAddressUtils;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** pasv_addr and pasv_addr6: which address a slave announces per family. No real DNS lookups. */
public class PassiveAddressesTest {

    private static final int V4 = InetAddressUtils.AF_INET;
    private static final int V6 = InetAddressUtils.AF_INET6;

    /**
     * Like InetAddress.getByName: the FIRST address. Literals resolve to themselves; test host names have
     * fixed answers (dual stack with the IPv6 record first, as with preferIPv6Addresses); others fail.
     */
    private static final PassiveAddresses.Resolver RESOLVER = host -> {
        Map<String, String> names = Map.of(
                "dual-v4first.example", "192.0.2.30",
                "dual-v6first.example", "2001:db8::30",
                "v4only.example", "192.0.2.40");
        String answer = names.get(host);
        if (answer != null) {
            return InetAddress.ofLiteral(answer);
        }
        if (host.matches("[0-9a-fA-F:.]+")) {
            return InetAddress.ofLiteral(host);
        }
        throw new UnknownHostException(host);
    };

    private static PassiveAddresses resolve(String pasvAddr, String pasvAddr6) {
        return PassiveAddresses.resolve(pasvAddr, pasvAddr6, RESOLVER);
    }

    private static String str(InetAddress a) {
        return a == null ? null : a.getHostAddress();
    }

    // ---- characterization: without pasv_addr6, every family gets what pasv_addr gave before ----

    @Test
    public void ipv4PasvAddrAlone() {
        PassiveAddresses p = resolve("192.0.2.30", null);
        assertEquals("192.0.2.30", str(p.forFamily(V4)));
        assertNull(p.forFamily(V6));
        assertEquals("192.0.2.30", str(p.preferring(V4)));
        // an IPv6 client still gets the IPv4 address, as before (net-prt 1 in the EPSV reply)
        assertEquals("192.0.2.30", str(p.preferring(V6)));
    }

    @Test
    public void ipv6PasvAddrAlone() {
        PassiveAddresses p = resolve("2001:db8::20", null);
        assertNull(p.forFamily(V4));
        // PASV gets the IPv6 address, which it then refuses (a 227 reply can't hold it), as before
        assertEquals("2001:db8:0:0:0:0:0:20", str(p.preferring(V4)));
        assertEquals("2001:db8:0:0:0:0:0:20", str(p.preferring(V6)));
    }

    @Test
    public void dualStackHostNameKeepsOnlyItsFirstAddressForEveryClient() {
        // before: one lookup, the first address, for PASV and EPSV alike; an IPv6 client must not now
        // be sent to the AAAA address, which the slave may not listen on (bind.ip) or the firewall block
        PassiveAddresses p = resolve("dual-v4first.example", null);
        assertEquals("192.0.2.30", str(p.preferring(V4)));
        assertEquals("192.0.2.30", str(p.preferring(V6)));
        assertNull(p.forFamily(V6));

        PassiveAddresses q = resolve("dual-v6first.example", null);
        assertEquals("2001:db8:0:0:0:0:0:30", str(q.preferring(V4)));
        assertEquals("2001:db8:0:0:0:0:0:30", str(q.preferring(V6)));
        assertNull(q.forFamily(V4));
    }

    @Test
    public void unresolvableNameGivesNothingAndKeepsTheName() {
        PassiveAddresses p = resolve("nowhere.invalid", null);
        assertNull(p.preferring(V4));
        assertNull(p.preferring(V6));
        assertEquals("nowhere.invalid", p.name());
    }

    // ---- new: pasv_addr6 ----

    @Test
    public void pasvAddr6AddsTheIpv6Address() {
        PassiveAddresses p = resolve("192.0.2.30", "2001:db8::20");
        assertEquals("192.0.2.30", str(p.preferring(V4)));
        assertEquals("2001:db8:0:0:0:0:0:20", str(p.preferring(V6)));
    }

    @Test
    public void pasvAddr6WithAHostNamePasvAddr() {
        PassiveAddresses p = resolve("dual-v4first.example", "2001:db8::99");
        assertEquals("192.0.2.30", str(p.forFamily(V4)));
        assertEquals("2001:db8:0:0:0:0:0:99", str(p.forFamily(V6)));
    }

    @Test
    public void pasvAddr6ReplacesAnIpv6PasvAddr() {
        PassiveAddresses p = resolve("2001:db8::1", "2001:db8::99");
        assertNull(p.forFamily(V4));
        assertEquals("2001:db8:0:0:0:0:0:99", str(p.forFamily(V6)));
    }

    @Test
    public void pasvAddr6ThatIsNotAnIpv6LiteralIsIgnored() {
        // host names too: pasv_addr6 never triggers a DNS lookup
        for (String bad : new String[]{"192.0.2.99", "::ffff:192.0.2.99", "v4only.example", "dual-v6first.example",
                "nowhere.invalid", "2001:db8::zz", "  "}) {
            PassiveAddresses p = resolve("192.0.2.30", bad);
            assertEquals("192.0.2.30", str(p.forFamily(V4)), bad);
            assertNull(p.forFamily(V6), bad);
            assertEquals("192.0.2.30", str(p.preferring(V6)), bad);
        }
    }

    @Test
    public void pasvAddr6WhenPasvAddrDoesNotResolve() {
        // pasv_addr is wrong but pasv_addr6 works: IPv6 clients are served, PASV gets the IPv6 one and refuses it
        PassiveAddresses p = resolve("nowhere.invalid", "2001:db8::20");
        assertNull(p.forFamily(V4));
        assertEquals("2001:db8:0:0:0:0:0:20", str(p.preferring(V4)));
    }

    @Test
    public void parsePasvAddr6() {
        assertEquals("2001:db8:0:0:0:0:0:5", str(PassiveAddresses.parsePasvAddr6(" 2001:db8::5 ")));
        assertEquals("0:0:0:0:0:0:0:1", str(PassiveAddresses.parsePasvAddr6("::1")));
        assertNull(PassiveAddresses.parsePasvAddr6(null));
        assertNull(PassiveAddresses.parsePasvAddr6(""));
        assertNull(PassiveAddresses.parsePasvAddr6("192.0.2.1"));
        assertNull(PassiveAddresses.parsePasvAddr6("localhost"));
    }
}
