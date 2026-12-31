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

import org.drftpd.common.exceptions.SSLServiceException;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import static org.drftpd.common.network.TlsTestKeys.MASTER_NAMED;
import static org.drftpd.common.network.TlsTestKeys.SLAVE_PEM;
import static org.drftpd.common.network.TlsTestKeys.config;
import static org.drftpd.common.network.TlsTestKeys.keystore;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Registration of a {@link TlsConfiguration} and the settings on everything the factories make. */
public class SSLServiceFactoriesTest {

    private static final String SUITE_13 = "TLS_AES_128_GCM_SHA256";
    private static final String SUITE_12 = "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256";
    private static final InetAddress LOCAL = InetAddress.getLoopbackAddress();

    private static TlsConfiguration twoSuites(String... more) {
        String[] own = {"verification_mode", "none", "supported_protocols.1", "TLSv1.2", "supported_protocols.2",
                "TLSv1.3", "cipher_suites.1", SUITE_12, "cipher_suites.2", "NO_SUCH_SUITE", "cipher_suites.3", SUITE_13};
        String[] all = Arrays.copyOf(own, own.length + more.length);
        System.arraycopy(more, 0, all, own.length, more.length);
        return config(all);
    }

    private static SSLService registered(TlsConfiguration config) throws SSLServiceException {
        SSLService service = new SSLService();
        service.registerSSLConfiguration("master.ssl.", config);
        return service;
    }

    private static void check(SSLParameters p) {
        assertArrayEquals(new String[]{SUITE_12, SUITE_13}, p.getCipherSuites());
        assertEquals(List.of("TLSv1.2", "TLSv1.3"), Arrays.stream(p.getProtocols()).sorted().toList());
        assertTrue(p.getUseCipherSuitesOrder());
        assertNull(p.getEndpointIdentificationAlgorithm());
    }

    @Test
    public void everySocketHasTheSettings() throws Exception {
        TlsConfiguration config = twoSuites();
        SSLSocketFactory factory = registered(config).sslSocketFactory(config);
        assertArrayEquals(new String[]{SUITE_12, SUITE_13}, factory.getDefaultCipherSuites());
        assertTrue(factory.getSupportedCipherSuites().length > 2);
        try (ServerSocket plain = new ServerSocket(0, 50, LOCAL)) {
            int port = plain.getLocalPort();
            String host = LOCAL.getHostAddress();
            try (Socket unconnected = factory.createSocket();
                 Socket byName = factory.createSocket(host, port);
                 Socket byAddress = factory.createSocket(LOCAL, port);
                 Socket byNameFrom = factory.createSocket(host, port, LOCAL, 0);
                 Socket byAddressFrom = factory.createSocket(LOCAL, port, LOCAL, 0);
                 Socket layered = factory.createSocket(new Socket(LOCAL, port), host, port, true)) {
                for (Socket socket : List.of(unconnected, byName, byAddress, byNameFrom, byAddressFrom, layered)) {
                    check(((SSLSocket) socket).getSSLParameters());
                    assertEquals(socket != unconnected, socket.isConnected());
                }
            }
        }
    }

    @Test
    public void everyListenerHasTheSettings() throws Exception {
        TlsConfiguration config = twoSuites("client_authentication", "required");
        SSLServerSocketFactory factory = registered(config).sslServerSocketFactory(config);
        assertArrayEquals(new String[]{SUITE_12, SUITE_13}, factory.getDefaultCipherSuites());
        assertTrue(factory.getSupportedCipherSuites().length > 2);
        try (ServerSocket unbound = factory.createServerSocket();
             ServerSocket port = factory.createServerSocket(0);
             ServerSocket backlog = factory.createServerSocket(0, 5);
             ServerSocket address = factory.createServerSocket(0, 5, LOCAL)) {
            for (ServerSocket listener : List.of(unbound, port, backlog, address)) {
                check(((SSLServerSocket) listener).getSSLParameters());
                assertTrue(((SSLServerSocket) listener).getNeedClientAuth());
                assertEquals(listener != unbound, listener.isBound());
            }
            assertEquals(LOCAL, address.getInetAddress());
        }
    }

    @Test
    public void clientAuthenticationOfTheListener() throws Exception {
        assertEquals("none", clientAuth("verification_mode", "none", "client_authentication", "none"));
        assertEquals("want", clientAuth("verification_mode", "none"));
        assertEquals("want", clientAuth("verification_mode", "certificate"));
        assertEquals("need", clientAuth("verification_mode", "certificate", "certificate_authorities.1",
                SLAVE_PEM.toString()));
    }

    private static String clientAuth(String... settings) throws Exception {
        TlsConfiguration config = config(keystore(MASTER_NAMED, settings));
        try (SSLServerSocket listener = (SSLServerSocket) registered(config).sslServerSocketFactory(config)
                .createServerSocket(0, 0, LOCAL)) {
            assertNull(listener.getSSLParameters().getEndpointIdentificationAlgorithm());
            return listener.getNeedClientAuth() ? "need" : listener.getWantClientAuth() ? "want" : "none";
        }
    }

    @Test
    public void theDefaultProtocolsAreEnabled() throws Exception {
        TlsConfiguration config = TlsConfiguration.load("master.ssl.", new Properties());
        try (SSLSocket socket = (SSLSocket) registered(config).sslSocketFactory(config).createSocket()) {
            assertEquals(List.of("TLSv1.1", "TLSv1.2", "TLSv1.3"),
                    Arrays.stream(socket.getEnabledProtocols()).sorted().toList());
        }
    }

    @Test
    public void unusableProtocolsAndCipherSuitesAreRefusedAtRegistration() {
        // One wrong name among good ones is refused too: Java would refuse it for each socket
        SSLServiceException e = assertThrows(SSLServiceException.class, () -> registered(config("verification_mode",
                "none", "supported_protocols.1", "TLSv1.3", "supported_protocols.2", "TLSv9")));
        assertTrue(e.getMessage().contains("[TLSv9]"), e.getMessage());
        Properties settings = new Properties();
        settings.setProperty("master.ssl.cipher_suites.1", "NO_SUCH_SUITE");
        e = assertThrows(SSLServiceException.class,
                () -> registered(TlsConfiguration.load("master.ssl.", settings)));
        assertEquals("none of the ciphers [NO_SUCH_SUITE] are supported by this JVM", e.getMessage());
    }

    @Test
    public void aPrefixIsRegisteredOnceButAFailureDoesNotTakeIt() throws Exception {
        SSLService service = new SSLService();
        TlsConfiguration missing = config("verification_mode", "certificate", "certificate_authorities.1",
                Path.of("no", "such", "file.pem").toString());
        assertThrows(TlsConfigException.class, () -> service.registerSSLConfiguration("master.ssl.", missing));
        assertThrows(SSLServiceException.class, () -> service.sslSocketFactory(missing));

        TlsConfiguration good = config("verification_mode", "none");
        service.registerSSLConfiguration("master.ssl.", good);
        SSLServiceException e = assertThrows(SSLServiceException.class,
                () -> service.registerSSLConfiguration("master.ssl.", good));
        assertEquals("Prefix master.ssl. already registered", e.getMessage());
        service.sslSocketFactory(good).createSocket().close();
    }

    @Test
    public void anUnknownConfigurationIsRefused() {
        SSLService service = new SSLService();
        TlsConfiguration config = config("verification_mode", "none");
        assertThrows(SSLServiceException.class, () -> service.sslSocketFactory(config));
        assertThrows(SSLServiceException.class, () -> service.sslServerSocketFactory(config));
        assertThrows(NullPointerException.class, () -> service.sslSocketFactory(null));
    }

    @Test
    public void theServiceIsShared() {
        assertSame(SSLService.getSSLService(), SSLService.getSSLService());
        assertFalse(SSLService.getSSLService() == new SSLService());
    }
}
