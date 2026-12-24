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
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.network.Session;
import org.drftpd.master.slavemanagement.PassiveAddresses;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.slavemanagement.SlaveManager;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.slave.exceptions.ObjectNotFoundException;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.PropertyResourceBundle;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    /**
     * An online slave that connected from 10.8.0.5 (a VPN address): getPASVIP() is pasv_addr when set, else
     * that address, as in RemoteSlave.
     */
    private static class OnlineSlave extends RemoteSlave {
        OnlineSlave() {
            super("slave1");
        }

        @Override
        public void commit() {
        }

        @Override
        public boolean isOnline() {
            return true;
        }

        @Override
        public String getPASVIP() {
            return getProperty("pasv_addr", "10.8.0.5");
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

    /** Stands in for the control connection that sent the command. */
    private static final class StubSession extends Session {
        @Override
        public boolean isSecure() {
            return false;
        }

        @Override
        public void printOutput(Object o) {
        }

        @Override
        public void printOutput(int code, Object o) {
        }
    }

    /** A slave manager that knows one slave, slave1. */
    private static final class OneSlaveManager extends SlaveManager {
        private final RemoteSlave _slave;

        OneSlaveManager(RemoteSlave slave) {
            super("SITE SLAVE pasv_addr6 test");
            _slave = slave;
        }

        @Override
        public RemoteSlave getRemoteSlave(String name) throws ObjectNotFoundException {
            if (name.equals(_slave.getName())) {
                return _slave;
            }
            throw new ObjectNotFoundException(name);
        }
    }

    /** Runs the real SITE SLAVE command method, with the real reply texts of the default FTP theme. */
    private static CommandResponse siteSlave(RemoteSlave slave, String arguments) throws Exception {
        new DummyGlobalContext().setSlaveManager(new OneSlaveManager(slave));
        SlaveManagement command = new SlaveManagement();
        Field bundle = SlaveManagement.class.getDeclaredField("_bundle");
        bundle.setAccessible(true);
        try (InputStream theme = SlaveManagementPasvAddr6Test.class
                .getResourceAsStream("/master/config/themes/ftp/slavemanagement.theme.default")) {
            bundle.set(command, new PropertyResourceBundle(theme));
        }
        CommandRequest request = new CommandRequest("SITE SLAVE", arguments, new DirectoryHandle("/"), null,
                new StubSession(), new Properties());
        return command.doSITE_SLAVE(request);
    }

    @Test
    public void siteSlaveSetRefusesAWrongValueAndStoresNothing() throws Exception {
        RemoteSlave rslave = new MemorySlave();

        CommandResponse unusable = siteSlave(rslave, "slave1 SET pasv_addr6 ff02::1");
        assertTrue(unusable.getComment().get(0).startsWith("Invalid pasv_addr6 ff02::1: a multicast address"),
                unusable.getComment().toString());
        assertNull(rslave.getProperty(PassiveAddresses.PASV_ADDR6, null));

        CommandResponse notIpv6 = siteSlave(rslave, "slave1 SET pasv_addr6 slave1.example.com");
        assertEquals("Invalid pasv_addr6 slave1.example.com: expected an IPv6 address, such as 2001:db8::5",
                notIpv6.getComment().get(0));
        assertNull(rslave.getProperty(PassiveAddresses.PASV_ADDR6, null));
    }

    @Test
    public void siteSlaveSetStoresTheShortFormAndUnsetRemovesIt() throws Exception {
        RemoteSlave rslave = new MemorySlave();

        CommandResponse set = siteSlave(rslave, "slave1 SET pasv_addr6 2001:DB8:0:0:0:0:0:5");
        assertTrue(set.getComment().get(0).contains("pasv_addr6 was set to 2001:db8::5"), set.getComment().toString());
        assertEquals("2001:db8::5", rslave.getProperty(PassiveAddresses.PASV_ADDR6, null));

        CommandResponse unset = siteSlave(rslave, "slave1 UNSET pasv_addr6");
        assertTrue(unset.getComment().get(0).contains("Removed pasv_addr6 with value 2001:db8::5"), unset.getComment().toString());
        assertNull(rslave.getProperty(PassiveAddresses.PASV_ADDR6, null));

        CommandResponse again = siteSlave(rslave, "slave1 UNSET pasv_addr6");
        assertFalse(again.getComment().get(0).startsWith("Removed"), again.getComment().toString());
    }

    // SITE SLAVE <name>: the lines about the addresses passive transfers give clients

    @Test
    public void passiveAddressEnvWithoutPasvAddr() {
        Map<String, Object> env = SlaveManagement.passiveAddressEnv("10.8.0.5", null, null);
        assertEquals("10.8.0.5", env.get("slaveip"));
        assertEquals("address the slave connected from", env.get("slaveipsource"));
        assertFalse(env.containsKey("slaveip6"));
    }

    @Test
    public void passiveAddressEnvWithPasvAddrAndPasvAddr6() {
        Map<String, Object> env = SlaveManagement.passiveAddressEnv("203.0.113.5", "203.0.113.5", "2001:DB8:0:0:0:0:0:5");
        assertEquals("203.0.113.5", env.get("slaveip"));
        assertEquals("pasv_addr", env.get("slaveipsource"));
        assertEquals("2001:db8::5", env.get("slaveip6"));
    }

    @Test
    public void passiveAddressEnvIgnoresAnUnusablePasvAddr6() {
        // ignored at PASV time too (PassiveAddresses), so not shown as given to clients
        assertFalse(SlaveManagement.passiveAddressEnv("203.0.113.5", "203.0.113.5", "ff02::1").containsKey("slaveip6"));
        assertFalse(SlaveManagement.passiveAddressEnv("203.0.113.5", "203.0.113.5", "").containsKey("slaveip6"));
    }

    @Test
    public void siteSlaveOnlineWithoutPasvAddrShowsTheConnectionAddress() throws Exception {
        List<String> lines = siteSlave(new OnlineSlave(), "slave1").getComment();
        assertTrue(lines.contains("slave1: passive transfers give clients 10.8.0.5 (from address the slave connected from)."),
                lines.toString());
        assertTrue(lines.stream().noneMatch(l -> l.contains("IPv6 clients")), lines.toString());
    }

    @Test
    public void siteSlaveOnlineShowsBindDataIp() throws Exception {
        RemoteSlave rslave = new OnlineSlave() {
            @Override
            public String getPASVIP() {
                return "198.51.100.20";
            }

            @Override
            public String getPassiveAddressSource() {
                return "bind.data.ip of the slave";
            }
        };
        rslave.setReportedDataAddresses("198.51.100.20,2001:db8::20");
        List<String> lines = siteSlave(rslave, "slave1").getComment();
        assertTrue(lines.contains("slave1: passive transfers give clients 198.51.100.20 (from bind.data.ip of the slave)."),
                lines.toString());
        assertTrue(lines.contains("slave1: bind.data.ip of the slave is 198.51.100.20, 2001:db8::20."), lines.toString());
        List<String> without = siteSlave(new OnlineSlave(), "slave1").getComment();
        assertTrue(without.stream().noneMatch(l -> l.contains("bind.data.ip")), without.toString());
    }

    @Test
    public void siteSlaveOnlineWithPasvAddrShowsIt() throws Exception {
        RemoteSlave rslave = new OnlineSlave();
        rslave.setProperty("pasv_addr", "203.0.113.5");
        List<String> lines = siteSlave(rslave, "slave1").getComment();
        assertTrue(lines.contains("slave1: passive transfers give clients 203.0.113.5 (from pasv_addr)."), lines.toString());
        assertTrue(lines.stream().noneMatch(l -> l.contains("IPv6 clients")), lines.toString());
    }

    @Test
    public void siteSlaveOnlineWithPasvAddr6ShowsBothLines() throws Exception {
        RemoteSlave rslave = new OnlineSlave();
        rslave.setProperty("pasv_addr", "203.0.113.5");
        rslave.setProperty(PassiveAddresses.PASV_ADDR6, "2001:db8::5");
        List<String> lines = siteSlave(rslave, "slave1").getComment();
        assertTrue(lines.contains("slave1: passive transfers give clients 203.0.113.5 (from pasv_addr)."), lines.toString());
        assertTrue(lines.contains("slave1: IPv6 clients using EPSV ADDRESS get 2001:db8::5 (from pasv_addr6)."),
                lines.toString());
    }

    @Test
    public void siteSlaveOfflineShowsNoPassiveAddressLine() throws Exception {
        RemoteSlave rslave = new MemorySlave();
        rslave.setProperty(PassiveAddresses.PASV_ADDR6, "2001:db8::5");
        List<String> lines = siteSlave(rslave, "slave1").getComment();
        assertTrue(lines.stream().noneMatch(l -> l.contains("passive transfers give") || l.contains("IPv6 clients")),
                lines.toString());
    }
}
