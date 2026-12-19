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
package org.drftpd.master.commands.slavemanagement;

import org.drftpd.common.network.InetAddressUtils;
import org.drftpd.master.slavemanagement.PassiveAddresses;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * SITE SLAVE name SET pasv_addr6 / UNSET pasv_addr6: what is refused, what is stored, and that UNSET
 * gives back the slave as it was without pasv_addr6.
 */
public class SlaveManagementPasvAddr6Test {

    /** A slave whose property changes are not written to disk. */
    private static final class MemorySlave extends RemoteSlave {
        MemorySlave() {
            super("slave1");
        }

        @Override
        public void commit() {
        }
    }

    @Test
    public void ipv6LiteralIsStoredInShortForm() {
        assertEquals("2001:db8::5", SlaveManagement.pasvAddr6Value("2001:DB8:0:0:0:0:0:5"));
        assertEquals("2001:db8::5", SlaveManagement.pasvAddr6Value("2001:db8::5"));
        assertEquals("2001:db8::1", SlaveManagement.pasvAddr6Value("2001:db8::1"));
        assertEquals("fd00::1", SlaveManagement.pasvAddr6Value("fd00::1"));
        assertEquals("fe80::1", SlaveManagement.pasvAddr6Value("fe80::1"));
        // loopback is accepted, as 127.0.0.1 is for pasv_addr (client on the same host)
        assertEquals("::1", SlaveManagement.pasvAddr6Value("::1"));
    }

    @Test
    public void addressesNoClientCanReachAreRefused() {
        assertNull(SlaveManagement.pasvAddr6Value("::"));
        assertNull(SlaveManagement.pasvAddr6Value("ff02::1"));
        assertNull(SlaveManagement.pasvAddr6Value("::192.0.2.1"));
        assertNull(SlaveManagement.pasvAddr6Value("::ffff:0:192.0.2.1"));
    }

    @Test
    public void unusableStoredValueIsIgnoredNotFatal() {
        PassiveAddresses resolved = PassiveAddresses.resolve("192.0.2.10", "ff02::1");
        assertNull(resolved.forFamily(InetAddressUtils.AF_INET6));
        assertEquals("192.0.2.10", resolved.forFamily(InetAddressUtils.AF_INET).getHostAddress());
    }

    @Test
    public void ipv4LiteralIsRefused() {
        assertNull(SlaveManagement.pasvAddr6Value("192.0.2.1"));
    }

    @Test
    public void hostNameIsRefused() {
        // no DNS lookup: a name is refused even if it has an AAAA record
        assertNull(SlaveManagement.pasvAddr6Value("localhost"));
        assertNull(SlaveManagement.pasvAddr6Value("slave1.example.com"));
    }

    @Test
    public void ipv4MappedAddressIsRefused() {
        // Java turns ::ffff:a.b.c.d into an IPv4 address, which an IPv6 client can't use
        assertNull(SlaveManagement.pasvAddr6Value("::ffff:192.0.2.1"));
        assertNull(SlaveManagement.pasvAddr6Value("::ffff:c000:201"));
    }

    @Test
    public void otherValuesAreRefused() {
        assertNull(SlaveManagement.pasvAddr6Value("fe80::1%eth0"));
        assertNull(SlaveManagement.pasvAddr6Value("[2001:db8::5]"));
        assertNull(SlaveManagement.pasvAddr6Value("2001:db8::5::6"));
    }

    @Test
    public void unsetGivesBackTheSlaveWithoutPasvAddr6() throws Exception {
        RemoteSlave rslave = new MemorySlave();
        rslave.setProperty("pasv_addr", "192.0.2.10");
        rslave.setProperty(PassiveAddresses.PASV_ADDR6, SlaveManagement.pasvAddr6Value("2001:db8::20"));
        PassiveAddresses set = PassiveAddresses.resolve(rslave.getProperty("pasv_addr", null),
                rslave.getProperty(PassiveAddresses.PASV_ADDR6, null));
        assertEquals("2001:db8::20", InetAddressUtils.toShortString(set.forFamily(InetAddressUtils.AF_INET6)));

        assertEquals("2001:db8::20", rslave.removeProperty(PassiveAddresses.PASV_ADDR6));

        assertNull(rslave.getProperty(PassiveAddresses.PASV_ADDR6, null));
        PassiveAddresses unset = PassiveAddresses.resolve(rslave.getProperty("pasv_addr", null),
                rslave.getProperty(PassiveAddresses.PASV_ADDR6, null));
        assertNull(unset.forFamily(InetAddressUtils.AF_INET6));
        assertEquals("192.0.2.10", unset.forFamily(InetAddressUtils.AF_INET).getHostAddress());
        assertEquals("192.0.2.10", unset.preferring(InetAddressUtils.AF_INET6).getHostAddress());
    }
}
