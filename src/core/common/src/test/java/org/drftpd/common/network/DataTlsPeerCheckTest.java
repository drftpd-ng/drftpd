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

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;
import javax.security.auth.x500.X500Principal;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class DataTlsPeerCheckTest {

    private static final String PW = "test-only-pw";

    @TempDir
    static Path dir;

    /** self-signed, like genkey.sh */
    private static Path siteA;
    private static Path siteB;
    private static X509Certificate certA;
    private static X509Certificate certB;
    private static X509Certificate certExpired;
    /** a private CA, a leaf it signed (keystore with the chain), an expired leaf it signed */
    private static Path caPem;
    private static Path caLeafStore;
    private static X509Certificate caCert;
    private static X509Certificate caLeaf;
    private static X509Certificate caLeafExpired;
    private static Path otherCaPem;

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "keytool");
        cmd.addAll(Arrays.asList(args));
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(proc.waitFor(60, TimeUnit.SECONDS), "keytool timed out");
        assertEquals(0, proc.exitValue(), "keytool failed: " + cmd);
    }

    private static Path selfSigned(String name, String... extra) throws Exception {
        Path ks = dir.resolve(name + ".p12");
        List<String> args = new ArrayList<>(List.of("-genkeypair", "-keyalg", "EC", "-groupname", "secp384r1",
                "-alias", "drftpd", "-dname", "CN=" + name, "-keypass", PW, "-keystore", ks.toString(),
                "-storetype", "pkcs12", "-storepass", PW));
        args.addAll(Arrays.asList(extra));
        if (!args.contains("-validity")) {
            args.addAll(List.of("-validity", "2"));
        }
        keytool(args.toArray(new String[0]));
        return ks;
    }

    private static Path exportPem(Path ks, String alias, String name) throws Exception {
        Path pem = dir.resolve(name);
        keytool("-exportcert", "-rfc", "-alias", alias, "-keystore", ks.toString(), "-storepass", PW,
                "-file", pem.toString());
        return pem;
    }

    private static X509Certificate read(Path pem) throws Exception {
        try (InputStream in = Files.newInputStream(pem)) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    /** a leaf signed by the CA in caStore, its chain imported into its own keystore */
    private static Path signedLeaf(Path caStore, Path caPemFile, String name, String... gencertExtra)
            throws Exception {
        Path ks = dir.resolve(name + ".p12");
        keytool("-genkeypair", "-keyalg", "EC", "-groupname", "secp384r1", "-alias", "drftpd", "-dname",
                "CN=" + name, "-keypass", PW, "-keystore", ks.toString(), "-storetype", "pkcs12",
                "-storepass", PW, "-validity", "2");
        Path csr = dir.resolve(name + ".csr");
        keytool("-certreq", "-alias", "drftpd", "-keystore", ks.toString(), "-storepass", PW,
                "-file", csr.toString());
        Path cer = dir.resolve(name + ".cer");
        List<String> args = new ArrayList<>(List.of("-gencert", "-rfc", "-alias", "ca", "-keystore",
                caStore.toString(), "-storepass", PW, "-infile", csr.toString(), "-outfile", cer.toString()));
        args.addAll(Arrays.asList(gencertExtra));
        if (!args.contains("-validity")) {
            args.addAll(List.of("-validity", "2"));
        }
        keytool(args.toArray(new String[0]));
        keytool("-importcert", "-noprompt", "-alias", "ca", "-file", caPemFile.toString(), "-keystore",
                ks.toString(), "-storepass", PW);
        keytool("-importcert", "-noprompt", "-alias", "drftpd", "-file", cer.toString(), "-keystore",
                ks.toString(), "-storepass", PW);
        return ks;
    }

    @BeforeAll
    static void certificates() throws Exception {
        siteA = selfSigned("siteA");
        siteB = selfSigned("siteB");
        certA = read(exportPem(siteA, "drftpd", "siteA.pem"));
        certB = read(exportPem(siteB, "drftpd", "siteB.pem"));
        certExpired = read(exportPem(selfSigned("expired", "-startdate", "-10d", "-validity", "1"),
                "drftpd", "expired.pem"));

        Path caStore = dir.resolve("ca.p12");
        keytool("-genkeypair", "-keyalg", "EC", "-groupname", "secp384r1", "-alias", "ca", "-dname", "CN=testca",
                "-ext", "bc:c", "-keypass", PW, "-keystore", caStore.toString(), "-storetype", "pkcs12",
                "-storepass", PW, "-validity", "3");
        caPem = exportPem(caStore, "ca", "ca.pem");
        caCert = read(caPem);
        caLeafStore = signedLeaf(caStore, caPem, "leaf");
        caLeaf = read(dir.resolve("leaf.cer"));
        signedLeaf(caStore, caPem, "leafold", "-startdate", "-10d", "-validity", "1");
        caLeafExpired = read(dir.resolve("leafold.cer"));

        Path otherCa = dir.resolve("otherca.p12");
        keytool("-genkeypair", "-keyalg", "EC", "-groupname", "secp384r1", "-alias", "ca", "-dname",
                "CN=otherca", "-ext", "bc:c", "-keypass", PW, "-keystore", otherCa.toString(), "-storetype",
                "pkcs12", "-storepass", PW, "-validity", "3");
        otherCaPem = exportPem(otherCa, "ca", "otherca.pem");
    }

    private static Properties props(String... keyValues) {
        Properties p = new Properties();
        for (int i = 0; i < keyValues.length; i += 2) {
            p.setProperty(keyValues[i], keyValues[i + 1]);
        }
        return p;
    }

    private static TrustManager tm(String... keyValues) {
        return DataTlsPeerCheck.fromConfig(props(keyValues), null, "master.conf");
    }

    private static String fp(X509Certificate c) throws Exception {
        return DataTlsPeerCheck.fingerprint(c);
    }

    private static String configError(String... keyValues) {
        return assertThrows(DataTlsPeerCheck.ConfigException.class, () -> tm(keyValues)).getMessage();
    }

    // ---- off: today's behaviour ----

    @Test
    public void testOffIsTheOldTrustAll() throws Exception {
        for (TrustManager t : List.of(tm(), DataTlsPeerCheck.fromConfig(null, null, "slave.conf"),
                tm("ssl.data.verification_mode", "none"), tm("ssl.data.verification_mode", " NONE "),
                tm("unrelated.key", "x", "ssl.keystore.path", "config/drftpd.key"))) {
            // Characterization: a plain X509TrustManager (the JDK wraps it as before), null accepted issuers,
            // every chain accepted (self-signed, expired, empty) on both sides
            assertFalse(t instanceof X509ExtendedTrustManager);
            X509TrustManager x = assertInstanceOf(X509TrustManager.class, t);
            assertNull(x.getAcceptedIssuers());
            for (X509Certificate[] chain : new X509Certificate[][]{{certA}, {certExpired}, {caLeaf, caCert}, {}, null}) {
                assertDoesNotThrow(() -> x.checkServerTrusted(chain, "UNKNOWN"));
                assertDoesNotThrow(() -> x.checkClientTrusted(chain, "UNKNOWN"));
            }
            assertFalse(DataTlsPeerCheck.isChecking(t));
        }
    }

    @Test
    public void testNoneWithListsStillTrustsAll() throws Exception {
        TrustManager t = tm("ssl.data.verification_mode", "none", "ssl.data.fingerprint.1", fp(certA));
        assertFalse(DataTlsPeerCheck.isChecking(t));
        assertDoesNotThrow(() -> ((X509TrustManager) t).checkServerTrusted(new X509Certificate[]{certB}, "UNKNOWN"));
    }

    // ---- pins ----

    @Test
    public void testPinMatchAndMismatch() throws Exception {
        X509TrustManager t = (X509TrustManager) tm("ssl.data.verification_mode", "certificate",
                "ssl.data.fingerprint.1", fp(certA));
        assertTrue(DataTlsPeerCheck.isChecking(t));
        assertDoesNotThrow(() -> t.checkServerTrusted(new X509Certificate[]{certA}, "UNKNOWN"));
        CertificateException e = assertThrows(CertificateException.class,
                () -> t.checkServerTrusted(new X509Certificate[]{certB}, "UNKNOWN"));
        assertTrue(e.getMessage().contains(fp(certB)), e.getMessage());
        assertThrows(CertificateException.class, () -> t.checkServerTrusted(new X509Certificate[0], "UNKNOWN"));
        assertThrows(CertificateException.class, () -> t.checkServerTrusted(null, "UNKNOWN"));
        // only the leaf counts: a pinned certificate further up the chain does not let another leaf in
        assertThrows(CertificateException.class,
                () -> t.checkServerTrusted(new X509Certificate[]{certB, certA}, "UNKNOWN"));
        // the server side is unchanged
        assertDoesNotThrow(() -> t.checkClientTrusted(new X509Certificate[]{certB}, "UNKNOWN"));
        assertEquals(0, t.getAcceptedIssuers().length);
    }

    @Test
    public void testPinFormatsAndSeveralPins() throws Exception {
        String hex = fp(certB).substring("SHA256:".length());
        StringBuilder colons = new StringBuilder();
        for (int i = 0; i < hex.length(); i += 2) {
            colons.append(i == 0 ? "" : ":").append(hex, i, i + 2);
        }
        for (String form : List.of(hex.toLowerCase(), "sha-256:" + colons, "SHA256:" + colons, " " + hex + " ")) {
            X509TrustManager t = (X509TrustManager) tm("ssl.data.verification_mode", "certificate",
                    "ssl.data.fingerprint.1", fp(certA), "ssl.data.fingerprint.2", form);
            assertDoesNotThrow(() -> t.checkServerTrusted(new X509Certificate[]{certA}, "UNKNOWN"));
            assertDoesNotThrow(() -> t.checkServerTrusted(new X509Certificate[]{certB}, "UNKNOWN"), form);
        }
    }

    @Test
    public void testPinnedExpiredCertificateIsAccepted() throws Exception {
        // like SITE SLAVE SET fingerprint and server.N.ssl.fingerprint: a pin trusts that exact certificate
        X509TrustManager t = (X509TrustManager) tm("ssl.data.verification_mode", "certificate",
                "ssl.data.fingerprint.1", fp(certExpired));
        assertDoesNotThrow(() -> t.checkServerTrusted(new X509Certificate[]{certExpired}, "UNKNOWN"));
    }

    // ---- CA ----

    @Test
    public void testCaOkUnknownAndExpired() throws Exception {
        X509TrustManager t = (X509TrustManager) tm("ssl.data.verification_mode", "certificate",
                "ssl.data.certificate_authorities.1", caPem.toString());
        assertDoesNotThrow(() -> t.checkServerTrusted(new X509Certificate[]{caLeaf, caCert}, "UNKNOWN"));
        assertThrows(CertificateException.class,
                () -> t.checkServerTrusted(new X509Certificate[]{certA}, "UNKNOWN"));
        assertThrows(CertificateException.class,
                () -> t.checkServerTrusted(new X509Certificate[]{caLeafExpired, caCert}, "UNKNOWN"));

        X509TrustManager other = (X509TrustManager) tm("ssl.data.verification_mode", "certificate",
                "ssl.data.certificate_authorities.1", otherCaPem.toString());
        assertThrows(CertificateException.class,
                () -> other.checkServerTrusted(new X509Certificate[]{caLeaf, caCert}, "UNKNOWN"));
    }

    @Test
    public void testCaOrPin() throws Exception {
        X509TrustManager t = (X509TrustManager) tm("ssl.data.verification_mode", "certificate",
                "ssl.data.certificate_authorities.1", caPem.toString(), "ssl.data.fingerprint.1", fp(certA));
        assertDoesNotThrow(() -> t.checkServerTrusted(new X509Certificate[]{caLeaf, caCert}, "UNKNOWN"));
        assertDoesNotThrow(() -> t.checkServerTrusted(new X509Certificate[]{certA}, "UNKNOWN"));
        assertThrows(CertificateException.class, () -> t.checkServerTrusted(new X509Certificate[]{certB}, "UNKNOWN"));
    }

    @Test
    public void testRelativeCaPathUsesBaseDir() {
        TrustManager t = DataTlsPeerCheck.fromConfig(props("ssl.data.verification_mode", "certificate",
                "ssl.data.certificate_authorities.1", caPem.getFileName().toString()), dir, "slave.conf");
        assertTrue(DataTlsPeerCheck.isChecking(t));
    }

    // ---- configuration fails closed ----

    @Test
    public void testBadValuesFailClosed() throws Exception {
        String m = configError("ssl.data.verification_mode", "yes");
        assertTrue(m.contains("ssl.data.verification_mode") && m.contains("yes"), m);
        m = configError("ssl.data.verification_mode", "full", "ssl.data.fingerprint.1", fp(certA));
        assertTrue(m.contains("ssl.data.verification_mode=full"), m);
        m = configError("ssl.data.verification_mode", "certificate");
        assertTrue(m.contains("ssl.data.fingerprint.1"), m);
        m = configError("ssl.data.fingerprint.1", fp(certA));
        assertTrue(m.contains("ssl.data.verification_mode is not set"), m);
        m = configError("ssl.data.certificate_authorities.1", caPem.toString());
        assertTrue(m.contains("ssl.data.verification_mode is not set"), m);
        m = configError("ssl.data.verification_mode", "certificate", "ssl.data.fingerprint.1", "ABCD");
        assertTrue(m.contains("ssl.data.fingerprint.1") && m.contains("ABCD"), m);
        m = configError("ssl.data.verification_mode", "certificate", "ssl.data.fingerprint.1", fp(certA),
                "ssl.data.fingerprint.3", fp(certB));
        assertTrue(m.contains("ssl.data.fingerprint.2"), m);
        m = configError("ssl.data.verification_mode", "certificate", "ssl.data.fingerprint.1", " ");
        assertTrue(m.contains("ssl.data.fingerprint.1") && m.contains("empty"), m);
        m = configError("ssl.data.verify", "true");
        assertTrue(m.contains("Unknown key ssl.data.verify"), m);
        m = configError("ssl.data.verification_mode", "certificate", "ssl.data.fingerprint", fp(certA));
        assertTrue(m.contains("Unknown key ssl.data.fingerprint "), m);
        m = configError("ssl.data.verification_mode", "certificate",
                "ssl.data.certificate_authorities.1", dir.resolve("missing.pem").toString());
        assertTrue(m.contains("ssl.data.certificate_authorities.1") && m.contains("missing.pem"), m);
        Path notPem = Files.writeString(dir.resolve("notpem.txt"), "hello");
        m = configError("ssl.data.verification_mode", "certificate",
                "ssl.data.certificate_authorities.1", notPem.toString());
        assertTrue(m.contains("ssl.data.certificate_authorities.1"), m);
        Path expiredPem = dir.resolve("expired.pem");
        m = configError("ssl.data.verification_mode", "certificate",
                "ssl.data.certificate_authorities.1", expiredPem.toString());
        assertTrue(m.contains("ssl.data.certificate_authorities.1") && m.contains("not valid now"), m);
    }

    @Test
    public void testInvalidCaPathIsAConfigError() {
        // NUL is refused in a path by every platform; the message must not carry it as is
        String m = configError("ssl.data.verification_mode", "certificate",
                "ssl.data.certificate_authorities.1", "config/fxp\u0000ca.pem");
        assertTrue(m.contains("ssl.data.certificate_authorities.1 in master.conf") && m.contains("fxp?ca.pem"), m);
    }

    @Test
    public void testCaFilesAreReadOnce() throws Exception {
        // the slave reads the keys at startup and builds its context on the first transfer: a CA file moved
        // meanwhile must not make every transfer fail
        Path ca = Files.copy(caPem, dir.resolve("moved.pem"));
        Properties p = props("ssl.keystore.path", siteB.toString(), "ssl.keystore.password", PW,
                "ssl.data.verification_mode", "certificate", "ssl.data.certificate_authorities.1", ca.toString());
        TrustManager check = DataTlsPeerCheck.fromConfig(p, null, "slave.conf");
        Files.delete(ca);
        SSLContext client = SSLGetContext.createSSLContext(p, null, check);
        try (Server leaf = new Server(context(caLeafStore), 0); Server a = new Server(context(siteA), 0)) {
            connect(client, leaf.port());
            assertThrows(SSLHandshakeException.class, () -> connect(client, a.port()));
        }
    }

    @Test
    public void testSubjectIsSafeToLog() {
        // the other site chooses its certificate's subject
        String name = new X500Principal("CN=\"evil\\0A2026-12-22 forged line\"").getName();
        assertTrue(name.contains("\n"), "the JDK keeps the line feed: " + name);
        assertEquals("CN=evil?2026-12-22 forged line", DataTlsPeerCheck.printable(name));
        assertEquals("a?b?c?d", DataTlsPeerCheck.printable("a\rb\u202Ec\u2028d"));
        assertEquals("CN=S\u00E9bastien, O=\u6771\u4EAC", DataTlsPeerCheck.printable("CN=S\u00E9bastien, O=\u6771\u4EAC"));
        assertEquals("x".repeat(256), DataTlsPeerCheck.printable("x".repeat(256)));
        assertEquals("x".repeat(256) + "...", DataTlsPeerCheck.printable("x".repeat(257)));
    }

    @Test
    public void testSslGetContextFailsClosed() throws Exception {
        Path ks = selfSigned("ctxbad");
        assertThrows(DataTlsPeerCheck.ConfigException.class, () -> SSLGetContext.createSSLContext(props(
                "ssl.keystore.path", ks.toString(), "ssl.keystore.password", PW,
                "ssl.data.verification_mode", "certificate")));
    }

    @Test
    public void testConfNameInMessages() {
        String m = assertThrows(DataTlsPeerCheck.ConfigException.class, () -> DataTlsPeerCheck.fromConfig(
                props("ssl.data.verification_mode", "x"), null, "slave.conf")).getMessage();
        assertTrue(m.contains("slave.conf"), m);
    }

    // ---- real TLS 1.3 handshakes, DrFTPD as client and as server ----

    /** A TLS server presenting the certificate of keystore ks; answers one byte per connection. */
    private static final class Server implements AutoCloseable {
        final SSLServerSocket socket;
        final Thread thread;

        Server(SSLContext ctx, int port) throws IOException {
            socket = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            thread = new Thread(() -> {
                while (!socket.isClosed()) {
                    try (SSLSocket s = (SSLSocket) socket.accept()) {
                        s.setSoTimeout(5000);
                        s.startHandshake();
                        OutputStream out = s.getOutputStream();
                        out.write(42);
                        out.flush();
                        s.getInputStream().read();
                    } catch (IOException ignored) {
                        // handshake refused by the client, or closed
                    }
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        @Override
        public void close() throws Exception {
            socket.close();
            thread.join(5000);
        }
    }

    private static SSLContext context(Path ks, String... dataKeys) throws Exception {
        String[] all = new String[dataKeys.length + 4];
        all[0] = "ssl.keystore.path";
        all[1] = ks.toString();
        all[2] = "ssl.keystore.password";
        all[3] = PW;
        System.arraycopy(dataKeys, 0, all, 4, dataKeys.length);
        return SSLGetContext.createSSLContext(props(all));
    }

    /** connects as TLS client (SSCN ON), like ActiveConnection; returns the session */
    private static SSLSession connect(SSLContext ctx, int port) throws IOException {
        try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket()) {
            s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
            s.setSoTimeout(5000);
            s.setUseClientMode(true);
            s.startHandshake();
            assertEquals(42, s.getInputStream().read());
            s.getOutputStream().write(1);
            return s.getSession();
        }
    }

    @Test
    public void testHandshakeAsClient() throws Exception {
        SSLContext serverA = context(siteA);
        SSLContext serverLeaf = context(caLeafStore);
        try (Server a = new Server(serverA, 0); Server leaf = new Server(serverLeaf, 0)) {
            // off: any certificate, as today
            assertEquals("TLSv1.3", connect(context(siteB), a.port()).getProtocol());
            // pinned match
            connect(context(siteB, "ssl.data.verification_mode", "certificate",
                    "ssl.data.fingerprint.1", fp(certA)), a.port());
            // pinned mismatch
            assertThrows(SSLHandshakeException.class, () -> connect(context(siteB,
                    "ssl.data.verification_mode", "certificate", "ssl.data.fingerprint.1", fp(certB)), a.port()));
            // CA: the server sends its chain
            connect(context(siteB, "ssl.data.verification_mode", "certificate",
                    "ssl.data.certificate_authorities.1", caPem.toString()), leaf.port());
            assertThrows(SSLHandshakeException.class, () -> connect(context(siteB,
                    "ssl.data.verification_mode", "certificate",
                    "ssl.data.certificate_authorities.1", caPem.toString()), a.port()));
            // the certificate is CN=leaf on 127.0.0.1 and is still accepted: no host name check
        }
    }

    @Test
    public void testServerSideUnchanged() throws Exception {
        // DrFTPD as TLS server (ordinary data connections, AUTH TLS) with the check on: a client that
        // presents no certificate, or one that is not pinned, still connects
        SSLContext server = context(siteA, "ssl.data.verification_mode", "certificate",
                "ssl.data.fingerprint.1", fp(certB));
        try (Server s = new Server(server, 0)) {
            connect(context(siteB), s.port());
            connect(context(caLeafStore), s.port());
        }
    }

    @Test
    public void testResumedSessionCannotSkipTheCheck() throws Exception {
        // TLS 1.3 resumption: a session cached for host:port after a checked handshake must not let
        // another certificate in at the same address. Site A answers, then site B takes its port.
        SSLContext client = context(siteB, "ssl.data.verification_mode", "certificate",
                "ssl.data.fingerprint.1", fp(certA));
        int port;
        try (Server a = new Server(context(siteA), 0)) {
            port = a.port();
            connect(client, port);
            SSLSession second = connect(client, port);
            assertArrayEquals(new X509Certificate[]{certA}, Arrays.copyOf(second.getPeerCertificates(), 1,
                    X509Certificate[].class));
        }
        try (Server b = new Server(context(siteB), port)) {
            assertThrows(SSLHandshakeException.class, () -> connect(client, port));
        }
    }
}
