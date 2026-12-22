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

import org.elasticsearch.common.ssl.SslConfiguration;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.drftpd.common.network.TlsTestKeys.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Master &lt;-&gt; slave TLS with real sockets on localhost: the master listens with
 * {@link SSLService#sslServerSocketFactory} like SlaveManager, the slave connects with
 * {@link SSLService#sslSocketFactory} like Slave.
 */
public class SSLServiceMasterSlaveTlsTest {

    /** Outcome of one master/slave handshake. */
    private static final class Result {
        volatile Throwable _master;
        volatile Throwable _slave;
        volatile Certificate[] _slaveCertificates;

        boolean connected() {
            return _master == null && _slave == null;
        }

        @Override
        public String toString() {
            return "master: " + _master + ", slave: " + _slave;
        }
    }

    /**
     * The master accepts one connection and the slave connects to host, then both exchange one byte.
     */
    private static Result connect(SslConfiguration master, SslConfiguration slave, String host) throws Exception {
        SSLService service = new SSLService();
        service.registerSSLConfiguration("slavemanager.ssl", master);
        service.registerSSLConfiguration("master.ssl", slave);
        Result result = new Result();
        try (SSLServerSocket server = (SSLServerSocket) service.sslServerSocketFactory(master)
                .createServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(30000);
            CompletableFuture<Void> masterSide = CompletableFuture.runAsync(() -> {
                try (SSLSocket socket = (SSLSocket) server.accept()) {
                    socket.setSoTimeout(30000);
                    socket.setUseClientMode(false);
                    socket.startHandshake();
                    try {
                        result._slaveCertificates = socket.getSession().getPeerCertificates();
                    } catch (SSLPeerUnverifiedException e) {
                        result._slaveCertificates = new Certificate[0];
                    }
                    socket.getOutputStream().write(1);
                    socket.getOutputStream().flush();
                    if (socket.getInputStream().read() != 2) {
                        throw new IllegalStateException("slave did not answer");
                    }
                } catch (Exception e) {
                    result._master = e;
                }
            });
            try (SSLSocket socket = slaveSocket(service, slave, host, server.getLocalPort())) {
                socket.startHandshake();
                if (socket.getInputStream().read() != 1) {
                    throw new IllegalStateException("master did not answer");
                }
                socket.getOutputStream().write(2);
                socket.getOutputStream().flush();
            } catch (Exception e) {
                result._slave = e;
            }
            masterSide.get(60, TimeUnit.SECONDS);
        }
        return result;
    }

    /** Opens the slave socket the way Slave does. */
    private static SSLSocket slaveSocket(SSLService service, SslConfiguration slave, String host, int port)
            throws Exception {
        SSLSocket socket = (SSLSocket) service.sslSocketFactory(slave).createSocket();
        socket.setSoTimeout(30000);
        socket.connect(new InetSocketAddress(host, port));
        socket.setUseClientMode(true);
        return socket;
    }

    // ---- the slave checking the master (master.ssl.* in slave.conf) ----

    @Test
    public void noneAcceptsAnyMasterCertificate() throws Exception {
        Result r = connect(config(keystore(MASTER_UNNAMED)), config("verification_mode", "none"), "localhost");
        assertTrue(r.connected(), r.toString());
    }

    @Test
    public void certificateChecksTheChainButNotTheHostName() throws Exception {
        Result r = connect(config(keystore(MASTER_UNNAMED)), config("verification_mode", "certificate",
                "certificate_authorities", MASTER_UNNAMED_PEM.toString()), "localhost");
        assertTrue(r.connected(), r.toString());
    }

    @Test
    public void certificateRefusesAnUntrustedMaster() throws Exception {
        Result r = connect(config(keystore(MASTER_UNNAMED)), config("verification_mode", "certificate",
                "certificate_authorities", MASTER_NAMED_PEM.toString()), "localhost");
        assertNotNull(r._slave, r.toString());
    }

    @Test
    public void fullRefusesAnUntrustedMaster() throws Exception {
        Result r = connect(config(keystore(MASTER_UNNAMED)), config("verification_mode", "full",
                "certificate_authorities", MASTER_NAMED_PEM.toString()), "localhost");
        assertNotNull(r._slave, r.toString());
    }

    @Test
    public void fullAcceptsAMasterCertificateForTheHostName() throws Exception {
        Result r = connect(config(keystore(MASTER_NAMED)), config("verification_mode", "full",
                "certificate_authorities", MASTER_NAMED_PEM.toString()), "localhost");
        assertTrue(r.connected(), r.toString());
    }

    @Test
    public void fullDoesNotCheckTheHostNameOn4x() throws Exception {
        // 4.x keeps this on purpose (the slave logs a WARN instead): the default genkey certificate
        // (CN=drftpd, no host name) used with full keeps connecting. 5.0 refuses it.
        Result r = connect(config(keystore(MASTER_UNNAMED)), config("verification_mode", "full",
                "certificate_authorities", MASTER_UNNAMED_PEM.toString()), "localhost");
        assertTrue(r.connected(), r.toString());
    }

    // ---- the master checking slaves (slavemanager.ssl.* in master.conf) ----

    private static SslConfiguration master(String... keyValues) {
        return config(keystore(MASTER_NAMED, keyValues));
    }

    private static SslConfiguration slaveWithoutKeystore() {
        return config("verification_mode", "none");
    }

    private static SslConfiguration slaveWithKeystore(Path ks) {
        return config(keystore(ks, "verification_mode", "none"));
    }

    @Test
    public void noneAcceptsASlaveWithoutCertificate() throws Exception {
        Result r = connect(master("verification_mode", "none", "client_authentication", "optional"),
                slaveWithoutKeystore(), "localhost");
        assertTrue(r.connected(), r.toString());
        assertEquals(0, r._slaveCertificates.length);
    }

    @Test
    public void noneStillSeesTheSlaveCertificateForPinning() throws Exception {
        // Fingerprint pinning (SlaveCertificatePin) reads the certificate the slave presented
        Result r = connect(master("verification_mode", "none", "client_authentication", "optional"),
                slaveWithKeystore(SLAVE), "localhost");
        assertTrue(r.connected(), r.toString());
        assertEquals(1, r._slaveCertificates.length);
        try (InputStream in = Files.newInputStream(SLAVE_PEM)) {
            assertEquals(CertificateFactory.getInstance("X.509").generateCertificate(in), r._slaveCertificates[0]);
        }
    }

    @Test
    public void requiredRefusesASlaveWithoutCertificate() throws Exception {
        Result r = connect(master("verification_mode", "certificate", "client_authentication", "required",
                "certificate_authorities", SLAVE_PEM.toString()), slaveWithoutKeystore(), "localhost");
        assertNotNull(r._master, r.toString());
    }

    @Test
    public void optionalRefusesAnUntrustedSlaveCertificate() throws Exception {
        Result r = connect(master("verification_mode", "certificate", "client_authentication", "optional",
                "certificate_authorities", SLAVE_PEM.toString()), slaveWithKeystore(MASTER_UNNAMED), "localhost");
        assertNotNull(r._master, r.toString());
    }

    @Test
    public void optionalAcceptsATrustedSlaveCertificate() throws Exception {
        Result r = connect(master("verification_mode", "certificate", "client_authentication", "optional",
                "certificate_authorities", SLAVE_PEM.toString()), slaveWithKeystore(SLAVE), "localhost");
        assertTrue(r.connected(), r.toString());
        assertEquals(1, r._slaveCertificates.length);
    }

    @Test
    public void optionalWithTheJavaTrustStoreAcceptsASlaveWithoutCertificate() throws Exception {
        // No certificate_authorities nor truststore: not the configuration the startup WARN is about
        Result r = connect(master("verification_mode", "certificate", "client_authentication", "optional"),
                slaveWithoutKeystore(), "localhost");
        assertTrue(r.connected(), r.toString());
    }

    @Test
    public void optionalWithConfiguredCaAcceptsASlaveWithoutCertificateOn4x() throws Exception {
        // 4.x keeps this on purpose (the master logs a WARN at startup). 5.0 refuses the slave.
        Result r = connect(master("verification_mode", "certificate", "client_authentication", "optional",
                "certificate_authorities", SLAVE_PEM.toString()), slaveWithoutKeystore(), "localhost");
        assertTrue(r.connected(), r.toString());
        assertEquals(0, r._slaveCertificates.length);
    }
}
