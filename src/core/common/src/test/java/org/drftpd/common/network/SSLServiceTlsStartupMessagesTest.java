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

import static org.drftpd.common.network.TlsTestKeys.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Startup log lines about master &lt;-&gt; slave TLS settings that do not check what they seem to.
 */
public class SSLServiceTlsStartupMessagesTest {

    private static final String MASTER = "slavemanager.ssl.";
    private static final String SLAVE_SIDE = "master.ssl.";

    @Test
    public void configuredTrust() {
        assertTrue(SSLService.hasConfiguredTrust(config("verification_mode", "certificate",
                "certificate_authorities", SLAVE_PEM.toString())));
        assertTrue(SSLService.hasConfiguredTrust(config("verification_mode", "full",
                "truststore.path", SLAVE_TRUSTSTORE.toString(), "truststore.password", PASSWORD)));
        // the trust store of the Java runtime, or nothing checked at all
        assertFalse(SSLService.hasConfiguredTrust(config("verification_mode", "certificate")));
        assertFalse(SSLService.hasConfiguredTrust(config("verification_mode", "full")));
        assertFalse(SSLService.hasConfiguredTrust(config("verification_mode", "none",
                "certificate_authorities", SLAVE_PEM.toString())));
    }

    @Test
    public void serverClientAuthWarning() {
        String warning = SSLService.serverClientAuthWarning(MASTER, config("verification_mode", "certificate",
                "client_authentication", "optional", "certificate_authorities", SLAVE_PEM.toString()));
        assertNotNull(warning);
        assertTrue(warning.startsWith("slavemanager.ssl.client_authentication is optional"), warning);
        assertTrue(warning.contains("verification_mode is certificate"), warning);
        assertTrue(warning.contains("slavemanager.ssl.client_authentication=required"), warning);
        assertNotNull(SSLService.serverClientAuthWarning(MASTER, config("verification_mode", "full",
                "client_authentication", "optional", "truststore.path", SLAVE_TRUSTSTORE.toString(),
                "truststore.password", PASSWORD)));
        // client_authentication is optional when the key is missing
        assertNotNull(SSLService.serverClientAuthWarning(MASTER, config("verification_mode", "certificate",
                "certificate_authorities", SLAVE_PEM.toString())));

        assertNull(SSLService.serverClientAuthWarning(MASTER, config("verification_mode", "certificate",
                "client_authentication", "required", "certificate_authorities", SLAVE_PEM.toString())));
        assertNull(SSLService.serverClientAuthWarning(MASTER, config("verification_mode", "certificate",
                "client_authentication", "none", "certificate_authorities", SLAVE_PEM.toString())));
        assertNull(SSLService.serverClientAuthWarning(MASTER, config("verification_mode", "none",
                "client_authentication", "optional", "certificate_authorities", SLAVE_PEM.toString())));
        assertNull(SSLService.serverClientAuthWarning(MASTER, config("verification_mode", "certificate",
                "client_authentication", "optional")));
        // the shipped master.conf.dist
        assertNull(SSLService.serverClientAuthWarning(MASTER, config("verification_mode", "none",
                "client_authentication", "optional")));
    }

    @Test
    public void serverHostnameNoteOnlyForFull() {
        String note = SSLService.serverHostnameNote(MASTER, config("verification_mode", "full"));
        assertNotNull(note);
        assertTrue(note.startsWith("slavemanager.ssl.verification_mode is full"), note);
        assertNull(SSLService.serverHostnameNote(MASTER, config("verification_mode", "certificate")));
        assertNull(SSLService.serverHostnameNote(MASTER, config("verification_mode", "none")));
    }

    @Test
    public void clientHostnameWarningOnlyForFull() {
        String warning = SSLService.clientHostnameWarning(SLAVE_SIDE, config("verification_mode", "full",
                "certificate_authorities", MASTER_NAMED_PEM.toString()), "master.example.net");
        assertNotNull(warning);
        assertTrue(warning.startsWith("master.ssl.verification_mode is full"), warning);
        assertTrue(warning.contains("master.example.net"), warning);
        assertNull(SSLService.clientHostnameWarning(SLAVE_SIDE, config("verification_mode", "certificate",
                "certificate_authorities", MASTER_NAMED_PEM.toString()), "master.example.net"));
        assertNull(SSLService.clientHostnameWarning(SLAVE_SIDE, config("verification_mode", "none"),
                "master.example.net"));
    }
}
