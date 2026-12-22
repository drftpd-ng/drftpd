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

import org.drftpd.common.network.TlsClientAuthentication;
import org.drftpd.common.network.TlsConfiguration;
import org.drftpd.common.network.TlsVerificationMode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the shipped master.conf.dist sets for slavemanager.ssl.*.
 */
public class MasterConfDistTlsTest {

    private static TlsConfiguration load() throws IOException {
        Properties properties = new Properties();
        try (var in = Files.newBufferedReader(Path.of("src/main/resources/master/config/master.conf.dist"))) {
            properties.load(in);
        }
        return TlsConfiguration.load("slavemanager.ssl.", properties);
    }

    @Test
    public void shippedSettings() throws IOException {
        TlsConfiguration configuration = load();
        assertEquals(List.of("TLSv1.3"), configuration.getSupportedProtocols());
        assertEquals(List.of("TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256"),
                configuration.getCipherSuites());
        assertEquals(TlsVerificationMode.NONE, configuration.getVerificationMode());
        assertEquals(TlsClientAuthentication.OPTIONAL, configuration.getClientAuthentication());
        // nothing to trust is configured, and the key is in config/drftpd.key, which genkey has yet to create
        assertFalse(configuration.hasConfiguredTrust());
        RuntimeException e = assertThrows(RuntimeException.class, configuration::createKeyManager);
        assertEquals("cannot read a [jks] keystore from [" + Path.of("config/drftpd.key").toAbsolutePath()
                + "] because the file does not exist", e.getMessage());
    }
}
