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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509KeyManager;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.spec.ECGenParameterSpec;

import static org.junit.jupiter.api.Assertions.*;

public class SharedTlsKeyTest {

    /** A certificate that only carries a public key, enough for the comparison. */
    private static final class KeyOnlyCertificate extends Certificate {
        private final PublicKey _key;
        private final byte[] _encoded;

        KeyOnlyCertificate(PublicKey key, byte[] encoded) {
            super("X.509");
            _key = key;
            _encoded = encoded;
        }

        @Override public byte[] getEncoded() { return _encoded; }
        @Override public void verify(PublicKey key) { }
        @Override public void verify(PublicKey key, String sigProvider) { }
        @Override public String toString() { return "KeyOnlyCertificate"; }
        @Override public PublicKey getPublicKey() { return _key; }
    }

    private static PublicKey newKey() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp384r1"));
        return gen.generateKeyPair().getPublic();
    }

    @Test
    public void theSameKeyIsDetectedEvenInTwoDifferentCertificates() throws Exception {
        PublicKey key = newKey();
        // the master's key copied to a slave, or a new certificate made for the same key
        assertTrue(SharedTlsKey.sameKey(new KeyOnlyCertificate(key, new byte[]{1}), new KeyOnlyCertificate(key, new byte[]{2})));
    }

    @Test
    public void differentKeysAreNotTheSame() throws Exception {
        assertFalse(SharedTlsKey.sameKey(new KeyOnlyCertificate(newKey(), new byte[]{1}),
                new KeyOnlyCertificate(newKey(), new byte[]{1})));
    }

    @Test
    public void aMissingCertificateIsNeverTheSame() throws Exception {
        Certificate c = new KeyOnlyCertificate(newKey(), new byte[]{1});
        assertFalse(SharedTlsKey.sameKey(c, null));
        assertFalse(SharedTlsKey.sameKey(null, c));
        assertFalse(SharedTlsKey.sameKey((Certificate) null, null));
        assertFalse(SharedTlsKey.sameKey(new KeyOnlyCertificate(null, new byte[]{1}), c));
    }

    @Test
    public void theAdviceNamesTheFix() {
        assertTrue(SharedTlsKey.ADVICE.contains("genkey"));
        assertTrue(SharedTlsKey.ADVICE.contains("drftpd.pem"));
        assertTrue(SharedTlsKey.ADVICE.contains("master.ssl.verification_mode=certificate"));
    }

    // ---- sameKey(SSLSocket) over a real loopback TLS connection ----

    private static final char[] PASSWORD = "changeit".toCharArray();

    private static KeyStore newKeyStore(Path dir, String name) throws Exception {
        Path file = dir.resolve(name + ".p12");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        Process p = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "drftpd",
                "-keyalg", "EC", "-groupname", "secp384r1", "-dname", "CN=drftpd", "-validity", "30",
                "-storetype", "PKCS12", "-keystore", file.toString(),
                "-storepass", new String(PASSWORD), "-keypass", new String(PASSWORD))
                .redirectErrorStream(true).start();
        byte[] out;
        try (InputStream in = p.getInputStream()) {
            out = in.readAllBytes();
        }
        assertTrue(p.waitFor(30, TimeUnit.SECONDS), "keytool timed out");
        assertEquals(0, p.exitValue(), "keytool failed: " + new String(out));
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file)) {
            ks.load(in, PASSWORD);
        }
        return ks;
    }

    private static KeyManager[] keyManagers(KeyStore keyStore) throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, PASSWORD);
        return kmf.getKeyManagers();
    }

    /** The key manager of a keystore, as the slave gets it from master.ssl.keystore.* */
    private static X509KeyManager keyManager(KeyStore keyStore) throws Exception {
        for (KeyManager km : keyManagers(keyStore)) {
            if (km instanceof X509KeyManager x509) {
                return x509;
            }
        }
        throw new AssertionError("no X509KeyManager");
    }

    /**
     * @param keyStore null for a context without any key of its own
     * @param trusted the keystore whose certificate (and nothing else) this end trusts: the peer's, so the
     * handshake runs the real certificate checks
     */
    private static SSLContext newContext(KeyStore keyStore, KeyStore trusted) throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        KeyManager[] kms = keyStore == null ? null : keyManagers(keyStore);
        KeyStore trustStore = KeyStore.getInstance("PKCS12");
        trustStore.load(null, null);
        trustStore.setCertificateEntry("peer", trusted.getCertificate("drftpd"));
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        ctx.init(kms, tmf.getTrustManagers(), null);
        return ctx;
    }

    /** Both ends of a completed handshake. */
    private record Pair(SSLSocket client, SSLSocket server) { }

    private interface Check {
        void run(Pair pair) throws Exception;
    }

    private static void withConnection(KeyStore serverKeys, KeyStore clientKeys, boolean needClientAuth, Check check)
            throws Exception {
        // each end trusts only the other end's certificate; the server trusts its own when the client has none
        SSLContext serverCtx = newContext(serverKeys, clientKeys == null ? serverKeys : clientKeys);
        SSLContext clientCtx = newContext(clientKeys, serverKeys);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        SSLSocket client = null;
        SSLSocket server = null;
        try (SSLServerSocket listener = (SSLServerSocket) serverCtx.getServerSocketFactory()
                .createServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            listener.setEnabledProtocols(new String[]{"TLSv1.3"});
            listener.setNeedClientAuth(needClientAuth);
            listener.setSoTimeout(15000);
            Callable<SSLSocket> accept = () -> {
                SSLSocket s = (SSLSocket) listener.accept();
                s.setSoTimeout(15000);
                s.startHandshake();
                return s;
            };
            Future<SSLSocket> accepted = executor.submit(accept);
            client = (SSLSocket) clientCtx.getSocketFactory()
                    .createSocket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
            client.setEnabledProtocols(new String[]{"TLSv1.3"});
            client.setSoTimeout(15000);
            client.startHandshake();
            server = accepted.get(20, TimeUnit.SECONDS);
            check.run(new Pair(client, server));
        } finally {
            if (client != null) {
                client.close();
            }
            if (server != null) {
                server.close();
            }
            executor.shutdownNow();
        }
    }

    @Test
    @Timeout(30)
    public void bothEndsWithTheSameKeyAreDetected(@TempDir Path dir) throws Exception {
        KeyStore shared = newKeyStore(dir, "shared");
        withConnection(shared, shared, true, pair -> {
            assertTrue(SharedTlsKey.sameKey(pair.client()));
            assertTrue(SharedTlsKey.sameKey(pair.server()));
        });
    }

    @Test
    @Timeout(30)
    public void bothEndsWithDifferentKeysAreNotTheSame(@TempDir Path dir) throws Exception {
        KeyStore serverKeys = newKeyStore(dir, "server");
        KeyStore clientKeys = newKeyStore(dir, "client");
        withConnection(serverKeys, clientKeys, true, pair -> {
            assertFalse(SharedTlsKey.sameKey(pair.client()));
            assertFalse(SharedTlsKey.sameKey(pair.server()));
        });
    }

    @Test
    @Timeout(30)
    public void noClientCertificateIsNeverTheSame(@TempDir Path dir) throws Exception {
        KeyStore serverKeys = newKeyStore(dir, "server");
        withConnection(serverKeys, null, false, pair -> {
            assertFalse(SharedTlsKey.sameKey(pair.client()));
            assertFalse(SharedTlsKey.sameKey(pair.server()));
        });
    }

    @Test
    @Timeout(30)
    public void anUnconnectedSocketIsNeverTheSame(@TempDir Path dir) throws Exception {
        KeyStore any = newKeyStore(dir, "any");
        SSLContext ctx = newContext(any, any);
        try (SSLSocket socket = (SSLSocket) ctx.getSocketFactory().createSocket()) {
            assertFalse(SharedTlsKey.sameKey(socket));
        }
    }

    // ---- the slave side check (SharedTlsKey.checkSlaveSide, called by Slave after the handshake) ----

    /** What checkSlaveSide logged. */
    private static final class Log {
        final List<String> warnings = new ArrayList<>();
        final List<Throwable> debugs = new ArrayList<>();

        void check(SSLSocket socket, java.util.function.Supplier<X509KeyManager> ownKeys) {
            SharedTlsKey.checkSlaveSide(socket, ownKeys, warnings::add, (message, e) -> debugs.add(e));
        }
    }

    @Test
    @Timeout(30)
    public void aSlaveWithTheMastersKeyWarnsOnceWithTheAdvice(@TempDir Path dir) throws Exception {
        KeyStore shared = newKeyStore(dir, "shared");
        withConnection(shared, shared, true, pair -> {
            Log log = new Log();
            log.check(pair.client(), () -> null);
            assertEquals(1, log.warnings.size());
            assertTrue(log.warnings.get(0).startsWith(SharedTlsKey.SLAVE_WARNING));
            assertTrue(log.warnings.get(0).endsWith(SharedTlsKey.ADVICE));
            assertTrue(log.debugs.isEmpty());
        });
    }

    @Test
    @Timeout(30)
    public void aSlaveWithTheMastersKeyWarnsEvenWhenTheMasterAsksForNoCertificate(@TempDir Path dir)
            throws Exception {
        KeyStore shared = newKeyStore(dir, "shared");
        // slavemanager.ssl.client_authentication=none: the slave sends no certificate
        withConnection(shared, shared, false, pair -> {
            // the master cannot tell
            assertFalse(SharedTlsKey.sameKey(pair.server()));
            assertFalse(SharedTlsKey.sameKey(pair.client()));
            // the slave can, from its own keystore
            X509KeyManager ownKeys = keyManager(shared);
            Log log = new Log();
            log.check(pair.client(), () -> ownKeys);
            assertEquals(1, log.warnings.size());
            assertTrue(log.warnings.get(0).endsWith(SharedTlsKey.ADVICE));
            assertTrue(log.debugs.isEmpty());
        });
    }

    @Test
    @Timeout(30)
    public void aSlaveWithItsOwnKeyLogsNothing(@TempDir Path dir) throws Exception {
        KeyStore masterKeys = newKeyStore(dir, "master");
        KeyStore slaveKeys = newKeyStore(dir, "slave");
        for (boolean clientAuth : new boolean[]{true, false}) {
            withConnection(masterKeys, slaveKeys, clientAuth, pair -> {
                X509KeyManager ownKeys = keyManager(slaveKeys);
                Log log = new Log();
                log.check(pair.client(), () -> ownKeys);
                assertTrue(log.warnings.isEmpty());
                assertTrue(log.debugs.isEmpty());
            });
        }
    }

    @Test
    @Timeout(30)
    public void aFailedCheckIsOnlyLoggedAtDebug(@TempDir Path dir) throws Exception {
        KeyStore masterKeys = newKeyStore(dir, "master");
        KeyStore slaveKeys = newKeyStore(dir, "slave");
        withConnection(masterKeys, slaveKeys, false, pair -> {
            Log log = new Log();
            RuntimeException failure = new IllegalStateException("unreadable keystore");
            assertDoesNotThrow(() -> log.check(pair.client(), () -> {
                throw failure;
            }));
            assertTrue(log.warnings.isEmpty());
            assertEquals(List.of(failure), log.debugs);
        });
        Log log = new Log();
        assertDoesNotThrow(() -> log.check(null, () -> null));
        assertTrue(log.warnings.isEmpty());
        assertEquals(1, log.debugs.size());
    }
}
