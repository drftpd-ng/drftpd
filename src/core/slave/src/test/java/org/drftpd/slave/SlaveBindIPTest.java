package org.drftpd.slave;

import org.drftpd.common.util.BindAddressList;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * bind.ip in slave.conf: a value that is set but cannot be resolved must stop the slave instead of
 * using every interface for the master link, the PASV listeners and the active connections.
 */
class SlaveBindIPTest {

    @Test
    void unresolvableBindIpStopsTheSlave() {
        Properties p = new Properties();
        p.setProperty("bind.ip", "no.such.host.invalid");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new Slave(p),
                "an invalid bind.ip must stop the slave");
        assertTrue(e.getMessage().contains("bind.ip='no.such.host.invalid'"), e.getMessage());
        assertTrue(e.getMessage().contains("slave.conf"), e.getMessage());
    }

    @Test
    void unsetBindIpMeansAllInterfaces() {
        assertNull(Slave.resolveBindIP(new Properties()));
    }

    @Test
    void emptyBindIpMeansAllInterfaces() {
        Properties p = new Properties();
        p.setProperty("bind.ip", "");
        assertNull(Slave.resolveBindIP(p));
        p.setProperty("bind.ip", "   ");
        assertNull(Slave.resolveBindIP(p));
    }

    @Test
    void validBindIpIsUsed() throws Exception {
        Properties p = new Properties();
        p.setProperty("bind.ip", "127.0.0.1");
        assertEquals(InetAddress.getByName("127.0.0.1"), Slave.resolveBindIP(p));
        p.setProperty("bind.ip", " ::1 ");
        assertEquals(InetAddress.getByName("::1"), Slave.resolveBindIP(p));
    }

    @Test
    void unresolvableBindIpIsRefusedByTheResolver() {
        Properties p = new Properties();
        p.setProperty("bind.ip", "no.such.host.invalid");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Slave.resolveBindIP(p));
        assertTrue(e.getMessage().contains("bind.ip='no.such.host.invalid'"), e.getMessage());
    }

    // RFC 0008 phase 2: lists, bind.master.ip and bind.data.ip

    private static Properties conf(String... keyValues) {
        Properties p = new Properties();
        for (int i = 0; i < keyValues.length; i += 2) {
            p.setProperty(keyValues[i], keyValues[i + 1]);
        }
        return p;
    }

    @Test
    void bindIpListIsTheDefaultOfBothRoles() throws Exception {
        Properties p = conf("bind.ip", "127.0.0.1, 127.0.0.2");
        BindAddressList bindIPs = Slave.resolveBindIPs(p);
        assertEquals(List.of(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("127.0.0.2")),
                bindIPs.getAddresses());
        assertEquals(InetAddress.getByName("127.0.0.1"), Slave.resolveBindIP(p));
        assertSame(bindIPs, Slave.resolveRoleBindIPs(p, "bind.master.ip", bindIPs, "the link"));
        assertSame(bindIPs, Slave.resolveRoleBindIPs(p, "bind.data.ip", bindIPs, "data"));
    }

    @Test
    void unsetRolesKeepOneBindIpAsBefore() throws Exception {
        // one bind.ip address, roles unset: no test bind, the address is used as in phase 1
        Properties p = conf("bind.ip", "192.0.2.1");
        BindAddressList bindIPs = Slave.resolveBindIPs(p);
        assertSame(bindIPs, Slave.resolveRoleBindIPs(p, "bind.master.ip", bindIPs, "the link"));
        assertSame(bindIPs, Slave.resolveRoleBindIPs(p, "bind.data.ip", bindIPs, "data"));
        assertTrue(Slave.resolveBindIPs(new Properties()).isAllInterfaces());
    }

    @Test
    void roleKeysOverrideBindIp() throws Exception {
        Properties p = conf("bind.ip", "127.0.0.2", "bind.master.ip", "127.0.0.1", "bind.data.ip", "*");
        BindAddressList bindIPs = Slave.resolveBindIPs(p);
        assertEquals(List.of(InetAddress.getByName("127.0.0.1")),
                Slave.resolveRoleBindIPs(p, "bind.master.ip", bindIPs, "the link").getAddresses());
        assertTrue(Slave.resolveRoleBindIPs(p, "bind.data.ip", bindIPs, "data").isAllInterfaces());
    }

    @Test
    void badRoleEntryIsRefusedNamingTheKey() {
        Properties p = conf("bind.data.ip", "127.0.0.1,,127.0.0.2");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Slave.resolveRoleBindIPs(p, "bind.data.ip", Slave.resolveBindIPs(p), "data"));
        assertTrue(e.getMessage().contains("bind.data.ip='127.0.0.1,,127.0.0.2' in slave.conf"), e.getMessage());
    }

    @Test
    void roleAddressNotOnThisHostIsRefusedAtStartup() {
        Properties p = conf("bind.master.ip", "192.0.2.1");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Slave.resolveRoleBindIPs(p, "bind.master.ip", Slave.resolveBindIPs(p), "the link"));
        assertTrue(e.getMessage().contains("bind.master.ip='192.0.2.1' in slave.conf"), e.getMessage());
        assertTrue(e.getMessage().contains("can't be bound"), e.getMessage());
    }

    @Test
    void badBindIpListStopsTheSlave() {
        Properties p = conf("bind.ip", "127.0.0.1, fe80::1%eth0");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new Slave(p));
        assertTrue(e.getMessage().contains("bind.ip='127.0.0.1, fe80::1%eth0' in slave.conf"), e.getMessage());
    }

    @Test
    void badRoleKeyStopsTheSlave() {
        Properties p = conf("bind.data.ip", "127.0.0.1,127.0.0.1");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new Slave(p));
        assertTrue(e.getMessage().contains("bind.data.ip="), e.getMessage());
    }

    private static BindAddressList list(String key, String value) {
        Properties p = new Properties();
        p.setProperty(key, value);
        return BindAddressList.resolve(p, key, "slave.conf");
    }

    @Test
    void mixedFamilyDataListIsWarnedNamingTheFirstAddress() {
        String w = Slave.mixedFamilyDataWarning(
                BindAddressList.resolveRole(props("bind.data.ip", "127.0.0.1, ::1"), "bind.data.ip", "slave.conf",
                        BindAddressList.allInterfaces()));
        assertNotNull(w);
        assertTrue(w.startsWith("bind.data.ip lists IPv4 and IPv6 addresses"), w);
        assertTrue(w.contains("bind only the first one, 127.0.0.1"), w);
        // inherited from bind.ip
        w = Slave.mixedFamilyDataWarning(list("bind.ip", "::1,127.0.0.1"));
        assertNotNull(w);
        assertTrue(w.startsWith("bind.data.ip (unset, so bind.ip) lists IPv4 and IPv6 addresses"), w);
        assertTrue(w.contains("bind only the first one, ::1"), w);
    }

    @Test
    void oneFamilyOrAllInterfacesIsNotWarned() {
        assertNull(Slave.mixedFamilyDataWarning(list("bind.data.ip", "127.0.0.1, 127.0.0.2")));
        assertNull(Slave.mixedFamilyDataWarning(list("bind.ip", "::1")));
        assertNull(Slave.mixedFamilyDataWarning(BindAddressList.allInterfaces()));
    }

    private static Properties props(String key, String value) {
        Properties p = new Properties();
        p.setProperty(key, value);
        return p;
    }
}
