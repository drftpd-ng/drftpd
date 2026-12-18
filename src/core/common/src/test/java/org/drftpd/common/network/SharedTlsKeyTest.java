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

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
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

    private static final class TrustAll implements X509TrustManager {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }

    /** @param keyStore null for a context without any key of its own */
    private static SSLContext newContext(KeyStore keyStore) throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        javax.net.ssl.KeyManager[] kms = null;
        if (keyStore != null) {
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keyStore, PASSWORD);
            kms = kmf.getKeyManagers();
        }
        ctx.init(kms, new TrustManager[]{new TrustAll()}, null);
        return ctx;
    }

    /** Both ends of a completed handshake. */
    private record Pair(SSLSocket client, SSLSocket server) { }

    private interface Check {
        void run(Pair pair) throws Exception;
    }

    private static void withConnection(KeyStore serverKeys, KeyStore clientKeys, boolean needClientAuth, Check check)
            throws Exception {
        SSLContext serverCtx = newContext(serverKeys);
        SSLContext clientCtx = newContext(clientKeys);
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
        SSLContext ctx = newContext(newKeyStore(dir, "any"));
        try (SSLSocket socket = (SSLSocket) ctx.getSocketFactory().createSocket()) {
            assertFalse(SharedTlsKey.sameKey(socket));
        }
    }
}
