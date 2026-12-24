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
package org.drftpd.slave.protocol;

import org.drftpd.common.protocol.HandshakeWrapper;
import org.drftpd.common.util.BindAddressList;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the slave sends in the handshake for bind.data.ip.
 */
public class SlaveDataAddressesSentTest {

    private static String sent(String bindIp, String bindDataIp) {
        Properties p = new Properties();
        if (bindIp != null) {
            p.setProperty("bind.ip", bindIp);
        }
        if (bindDataIp != null) {
            p.setProperty("bind.data.ip", bindDataIp);
        }
        return SlaveProtocolCentral.dataAddresses(BindAddressList.resolveRole(p, "bind.data.ip", "slave.conf",
                BindAddressList.resolve(p, "bind.ip", "slave.conf")));
    }

    @Test
    void nothingIsSentWithoutBindDataIp() {
        assertNull(sent(null, null));
        assertNull(sent("203.0.113.5", null));
        assertNull(sent("203.0.113.5, 2001:db8::5", " "));
        assertNull(SlaveProtocolCentral.dataAddresses(BindAddressList.allInterfaces()));
    }

    @Test
    void nothingIsSentForAllInterfaces() {
        assertNull(sent("203.0.113.5", "*"));
        assertNull(sent("203.0.113.5", "0.0.0.0"));
        assertNull(sent("203.0.113.5", "::"));
    }

    @Test
    void theAddressesAreSentAsLiteralsInOrder() {
        assertEquals("203.0.113.5", sent(null, "203.0.113.5"));
        assertEquals("2001:db8::5,203.0.113.5,10.0.0.1", sent("10.8.0.2", "2001:DB8:0::5, 203.0.113.5,10.0.0.1"));
    }

    @Test
    void atMostSixteenAreSent() throws Exception {
        InetAddress[] many = new InetAddress[HandshakeWrapper.MAX_DATA_ADDRESSES + 4];
        for (int i = 0; i < many.length; i++) {
            many[i] = InetAddress.getByName("203.0.113." + (i + 1));
        }
        String[] sent = SlaveProtocolCentral.dataAddresses(BindAddressList.of("bind.data.ip", many)).split(",");
        assertEquals(HandshakeWrapper.MAX_DATA_ADDRESSES, sent.length);
        assertEquals("203.0.113.16", sent[15]);
    }
}
