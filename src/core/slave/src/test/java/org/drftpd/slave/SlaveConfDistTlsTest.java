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
package org.drftpd.slave;

import org.drftpd.common.util.PropertyHelper;
import org.elasticsearch.common.ssl.SslClientAuthenticationMode;
import org.elasticsearch.common.ssl.SslConfiguration;
import org.elasticsearch.common.ssl.SslConfigurationLoader;
import org.elasticsearch.common.ssl.SslVerificationMode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the shipped slave.conf.dist sets for master.ssl.*.
 */
public class SlaveConfDistTlsTest {

    private static SslConfiguration load() throws IOException {
        Properties properties = new Properties();
        try (var in = Files.newBufferedReader(Path.of("src/main/resources/slave/config/slave.conf.dist"))) {
            properties.load(in);
        }
        return new SslConfigurationLoader("master.ssl.") {
            @Override
            protected String getSettingAsString(String key) {
                return properties.getProperty(key);
            }

            @Override
            protected char[] getSecureSetting(String key) {
                return null;
            }

            @Override
            protected List<String> getSettingAsList(String key) {
                return PropertyHelper.getStringListedProperty(properties, key);
            }
        }.load(Path.of(""));
    }

    @Test
    public void shippedSettings() throws IOException {
        SslConfiguration configuration = load();
        assertEquals(List.of("TLSv1.3"), configuration.getSupportedProtocols());
        assertEquals(List.of("TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256"),
                configuration.getCipherSuites());
        assertEquals(SslVerificationMode.NONE, configuration.getVerificationMode());
        assertEquals(SslClientAuthenticationMode.OPTIONAL, configuration.getClientAuth());
        // nothing to trust is configured, and the key is in config/drftpd.key, which genkey has yet to create
        assertTrue(configuration.getTrustConfig().getDependentFiles().isEmpty());
        assertEquals(List.of(Path.of("config/drftpd.key")),
                List.copyOf(configuration.getKeyConfig().getDependentFiles()));
        RuntimeException e = assertThrows(RuntimeException.class,
                () -> configuration.getKeyConfig().createKeyManager());
        assertEquals("cannot read a [jks] keystore from [" + Path.of("config/drftpd.key").toAbsolutePath()
                + "] because the file does not exist", e.getMessage());
    }
}
