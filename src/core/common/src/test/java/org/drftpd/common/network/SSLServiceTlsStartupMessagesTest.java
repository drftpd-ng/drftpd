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

import org.elasticsearch.common.ssl.SslClientAuthenticationMode;
import org.junit.jupiter.api.Test;

import static org.drftpd.common.network.TlsTestKeys.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Client authentication the master applies to slaves, and the startup lines about it.
 */
public class SSLServiceTlsStartupMessagesTest {

    private static final String MASTER = "slavemanager.ssl.";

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
    public void effectiveClientAuth() {
        assertEquals(SslClientAuthenticationMode.REQUIRED, SSLService.effectiveClientAuth(config("verification_mode",
                "certificate", "client_authentication", "optional", "certificate_authorities", SLAVE_PEM.toString())));
        assertEquals(SslClientAuthenticationMode.REQUIRED, SSLService.effectiveClientAuth(config("verification_mode",
                "full", "client_authentication", "optional", "truststore.path", SLAVE_TRUSTSTORE.toString(),
                "truststore.password", PASSWORD)));
        // client_authentication is optional when the key is missing
        assertEquals(SslClientAuthenticationMode.REQUIRED, SSLService.effectiveClientAuth(config("verification_mode",
                "certificate", "certificate_authorities", SLAVE_PEM.toString())));

        // unchanged: an explicit choice, no configured CA, or nothing checked
        assertEquals(SslClientAuthenticationMode.REQUIRED, SSLService.effectiveClientAuth(config("verification_mode",
                "certificate", "client_authentication", "required", "certificate_authorities", SLAVE_PEM.toString())));
        assertEquals(SslClientAuthenticationMode.NONE, SSLService.effectiveClientAuth(config("verification_mode",
                "certificate", "client_authentication", "none", "certificate_authorities", SLAVE_PEM.toString())));
        assertEquals(SslClientAuthenticationMode.OPTIONAL, SSLService.effectiveClientAuth(config("verification_mode",
                "certificate", "client_authentication", "optional")));
        assertEquals(SslClientAuthenticationMode.OPTIONAL, SSLService.effectiveClientAuth(config("verification_mode",
                "none", "client_authentication", "optional", "certificate_authorities", SLAVE_PEM.toString())));
        // the shipped master.conf.dist
        assertEquals(SslClientAuthenticationMode.OPTIONAL, SSLService.effectiveClientAuth(config("verification_mode",
                "none", "client_authentication", "optional")));
    }

    @Test
    public void serverClientAuthNote() {
        String note = SSLService.serverClientAuthNote(MASTER, config("verification_mode", "certificate",
                "client_authentication", "optional", "certificate_authorities", SLAVE_PEM.toString()));
        assertNotNull(note);
        assertTrue(note.startsWith("slavemanager.ssl.client_authentication is optional"), note);
        assertTrue(note.contains("verification_mode is certificate"), note);
        assertTrue(note.contains("treated as required"), note);
        assertTrue(note.contains("slavemanager.ssl.client_authentication=required"), note);

        assertNull(SSLService.serverClientAuthNote(MASTER, config("verification_mode", "certificate",
                "client_authentication", "required", "certificate_authorities", SLAVE_PEM.toString())));
        assertNull(SSLService.serverClientAuthNote(MASTER, config("verification_mode", "certificate",
                "client_authentication", "optional")));
        assertNull(SSLService.serverClientAuthNote(MASTER, config("verification_mode", "none",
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
}
