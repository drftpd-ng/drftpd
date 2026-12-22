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
package org.drftpd.master.commands.login;

import org.drftpd.common.network.SSLGetContext;
import org.drftpd.master.commands.login.ClientCertificate.Decision;
import org.drftpd.master.commands.login.ClientCertificate.Mode;
import org.drftpd.master.slavemanagement.SlaveCertificatePin;
import org.drftpd.master.tests.DummyUser;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public class ClientCertificateTest {

    private static final String PW = "test-only-pw";
    private static final String FP_A = "SHA256:" + "AB".repeat(32);
    private static final String FP_B = "SHA256:" + "CD".repeat(32);

    @TempDir
    static Path dir;

    private static SSLContext serverContext;
    private static KeyStore serverStore;
    private static KeyStore clientStore;

    @BeforeAll
    static void keys() throws Exception {
        Path server = keystore("server");
        Properties cfg = new Properties();
        cfg.setProperty(SSLGetContext.KEYSTORE_PATH_KEY, server.toString());
        cfg.setProperty(SSLGetContext.KEYSTORE_PASSWORD_KEY, PW);
        // the context the master really uses, with its trust manager
        serverContext = SSLGetContext.getSSLContext(cfg);
        serverStore = load(server);
        clientStore = load(keystore("client"));
    }

    private static KeyStore load(Path file) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file)) {
            ks.load(in, PW.toCharArray());
        }
        return ks;
    }

    private static Path keystore(String name) throws Exception {
        Path ks = dir.resolve(name + ".p12");
        Process proc = new ProcessBuilder(System.getProperty("java.home") + File.separator + "bin" + File.separator
                + "keytool", "-genkeypair", "-keyalg", "EC", "-groupname", "secp384r1", "-alias", name, "-dname",
                "CN=" + name, "-validity", "2", "-keystore", ks.toString(), "-storetype", "pkcs12", "-storepass", PW)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(proc.waitFor(60, TimeUnit.SECONDS), "keytool timed out");
        assertEquals(0, proc.exitValue(), "keytool failed");
        return ks;
    }

    private static Mode mode(String value) {
        Properties cfg = new Properties();
        if (value != null) {
            cfg.setProperty(ClientCertificate.CLIENT_AUTH_KEY, value);
        }
        return Mode.fromConfig(cfg);
    }

    @Test
    void modeFromConfig() {
        assertEquals(Mode.NONE, mode(null));
        assertEquals(Mode.NONE, mode(""));
        assertEquals(Mode.NONE, mode("none"));
        assertEquals(Mode.WANT, mode(" Want "));
        assertEquals(Mode.NEED, mode("need"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> mode("required"));
        assertTrue(e.getMessage().contains(ClientCertificate.CLIENT_AUTH_KEY), e.getMessage());
    }

    @Test
    void decisions() {
        // nobody configured: the password, whatever the certificate
        assertEquals(Decision.PASSWORD, ClientCertificate.decide(false, false, null, false));
        assertEquals(Decision.PASSWORD, ClientCertificate.decide(false, false, FP_A, false));
        assertEquals(Decision.PASSWORD, ClientCertificate.decide(false, false, FP_A, true));
        // usercertrequired
        assertEquals(Decision.MISSING, ClientCertificate.decide(true, false, null, false));
        assertEquals(Decision.MISMATCH, ClientCertificate.decide(true, false, FP_A, false));
        assertEquals(Decision.PASSWORD, ClientCertificate.decide(true, false, FP_A, true));
        // usercertlogin
        assertEquals(Decision.PASSWORD, ClientCertificate.decide(false, true, null, false));
        assertEquals(Decision.PASSWORD, ClientCertificate.decide(false, true, FP_A, false));
        assertEquals(Decision.LOGIN, ClientCertificate.decide(false, true, FP_A, true));
        // both
        assertEquals(Decision.MISSING, ClientCertificate.decide(true, true, null, false));
        assertEquals(Decision.MISMATCH, ClientCertificate.decide(true, true, FP_A, false));
        assertEquals(Decision.LOGIN, ClientCertificate.decide(true, true, FP_A, true));
        // no certificate can never count as one on the account
        assertEquals(Decision.PASSWORD, ClientCertificate.decide(false, true, null, true));
        assertEquals(Decision.MISSING, ClientCertificate.decide(true, true, null, true));
    }

    @Test
    void fingerprintsOfAnAccount() {
        DummyUser user = new DummyUser("alice");
        assertTrue(ClientCertificate.list(user).isEmpty());
        assertFalse(ClientCertificate.isOnAccount(user, null));
        assertFalse(ClientCertificate.isOnAccount(user, FP_A));

        assertTrue(ClientCertificate.add(user, FP_A));
        assertFalse(ClientCertificate.add(user, FP_A));
        assertTrue(ClientCertificate.add(user, FP_B));
        assertEquals(2, ClientCertificate.list(user).size());
        assertTrue(ClientCertificate.isOnAccount(user, FP_A));

        assertTrue(ClientCertificate.remove(user, FP_A));
        assertFalse(ClientCertificate.remove(user, FP_A));
        assertFalse(ClientCertificate.isOnAccount(user, FP_A));
        assertTrue(ClientCertificate.isOnAccount(user, FP_B));
        assertTrue(ClientCertificate.remove(user, FP_B));
        assertTrue(ClientCertificate.list(user).isEmpty());
    }

    @Test
    void fingerprintsPerAccountAreLimited() {
        DummyUser user = new DummyUser("alice");
        for (int i = 0; i < ClientCertificate.MAX_PER_USER; i++) {
            assertTrue(ClientCertificate.add(user, "SHA256:" + String.format("%064X", i)));
        }
        assertThrows(IllegalStateException.class, () -> ClientCertificate.add(user, FP_A));
    }

    /** @return the fingerprint the server sees after a handshake */
    private static String handshake(Mode mode, boolean withCertificate, String protocol) throws Exception {
        KeyManager[] keys = null;
        if (withCertificate) {
            KeyManagerFactory kmf = KeyManagerFactory.getInstance("PKIX");
            kmf.init(clientStore, PW.toCharArray());
            keys = kmf.getKeyManagers();
        }
        SSLContext client = SSLContext.getInstance("TLS");
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        trusted.setCertificateEntry("server", serverStore.getCertificate("server"));
        TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX");
        tmf.init(trusted);
        client.init(keys, tmf.getTrustManagers(), null);
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> clientDone = CompletableFuture.runAsync(() -> {
                try (SSLSocket s = (SSLSocket) client.getSocketFactory()
                        .createSocket(InetAddress.getLoopbackAddress(), listener.getLocalPort())) {
                    s.setSoTimeout(10000);
                    s.setEnabledProtocols(new String[]{protocol});
                    s.startHandshake();
                    s.getInputStream().read();
                } catch (IOException e) {
                    // the server side decides
                }
            });
            // like DataConnectionHandler.doAUTH
            try (Socket plain = listener.accept();
                 SSLSocket s = (SSLSocket) serverContext.getSocketFactory().createSocket(plain,
                         plain.getInetAddress().getHostAddress(), plain.getPort(), true)) {
                s.setUseClientMode(false);
                s.setSoTimeout(10000);
                mode.apply(s);
                s.startHandshake();
                return ClientCertificate.presentedFingerprint(s);
            } finally {
                clientDone.get(20, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void handshakeModesTls12() throws Exception {
        handshakeModes("TLSv1.2");
    }

    @Test
    void handshakeModesTls13() throws Exception {
        handshakeModes("TLSv1.3");
    }

    private static void handshakeModes(String protocol) throws Exception {
        String expected = SlaveCertificatePin.fingerprint((X509Certificate) clientStore.getCertificate("client"));

        assertNull(handshake(Mode.NONE, true, protocol));
        assertNull(handshake(Mode.WANT, false, protocol));
        assertEquals(expected, handshake(Mode.WANT, true, protocol));
        assertEquals(expected, handshake(Mode.NEED, true, protocol));
        assertThrows(IOException.class, () -> handshake(Mode.NEED, false, protocol));
    }
}
