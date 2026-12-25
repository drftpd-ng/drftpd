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
package org.drftpd.master.sitebot;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.drftpd.common.network.TlsConfigException;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.sitebot.config.ServerConfig;
import org.drftpd.master.sitebot.config.ServerConfig.TlsTrust;
import org.drftpd.master.sitebot.config.SiteBotConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The real connect path of the bot with SASL EXTERNAL and SCRAM, against a local ircd. For EXTERNAL that is a TLS
 * server which looks at the fingerprint of the client certificate, as services do.
 */
@Timeout(60)
public class SiteBotSaslMechanismConnectTest {

    private static final String HOST = "localhost";
    private static final char[] STOREPASS = "changeit".toCharArray();

    @TempDir
    static Path _dir;

    private static KeyStore _server;
    private static KeyStore _client;
    /** key and certificate of the bot */
    private static Path _pem;

    /** REFUSE and CLOSE ask for a certificate and do not accept any, by an alert or by closing the connection. */
    enum ClientAuth { WANT, NEED, REFUSE, REFUSE_TLS12, CLOSE }

    private record Connection(List<String> fingerprints, List<String> lines) {
    }

    private ServerSocket _ircd;
    private Thread _thread;
    private final List<Connection> _connections = new CopyOnWriteArrayList<>();
    private Object _savedConfig;
    private ClientAuth _auth;

    @BeforeAll
    public static void createCertificates() throws Exception {
        _server = SiteBotTlsVerificationTest.generate(_dir, "server", "CN=localhost", "SAN=dns:localhost");
        _client = SiteBotTlsVerificationTest.generate(_dir, "client", "CN=bot", "SAN=dns:bot");
        _pem = write("client.pem", pemKey(_client) + pemCertificate(_client));
    }

    @BeforeEach
    public void installConfig() throws Exception {
        SiteBotTestSupport.installUserManager();
        Field config = SiteBotTlsConnectTest.configField();
        _savedConfig = config.get(GlobalContext.getGlobalContext());
        config.set(GlobalContext.getGlobalContext(), SiteBotTlsConnectTest.emptyConfig());
    }

    @AfterEach
    public void tearDown() throws Exception {
        SiteBotTlsConnectTest.configField().set(GlobalContext.getGlobalContext(), _savedConfig);
        if (_ircd != null) {
            _ircd.close();
            _thread.join(5000);
        }
    }

    @Test
    public void externalLogsInWithTheCertificate() throws Exception {
        startTlsIrcd(ClientAuth.NEED, false);
        assertEquals("CONNECTED", connectOnce(external(true)));
        Connection c = _connections.get(0);
        assertEquals(List.of(fingerprint(_client)), c.fingerprints);
        assertEquals(List.of("CAP LS 302", "NICK drftpd", "USER drftpd 8 * :drftpd", "CAP REQ :sasl",
                "AUTHENTICATE EXTERNAL", "AUTHENTICATE +", "CAP END", "WHOIS drftpd"), c.lines.subList(0, 8));
    }

    @Test
    public void certificateIsSentWhateverIssuersTheServerLists() throws Exception {
        startTlsIrcd(ClientAuth.WANT, true);
        assertEquals("CONNECTED", connectOnce(external(true)));
        assertEquals(List.of(fingerprint(_client)), _connections.get(0).fingerprints);
    }

    @Test
    public void anotherServerDoesNotGetTheCertificate() throws Exception {
        startTlsIrcd(ClientAuth.WANT, false);
        Properties p = external(true);
        // the same ircd as server 2, once without SASL and once as server 3 with PLAIN and a stray client_cert
        for (int i = 2; i <= 3; i++) {
            for (String key : new String[]{"host", "port", "use_ssl", "ssl.fingerprint"}) {
                p.setProperty("server." + i + "." + key, p.getProperty("server.1." + key));
            }
        }
        p.setProperty("server.3.ssl.client_cert", _pem.toString());
        p.setProperty("server.3.sasl.username", "drftpd");
        p.setProperty("server.3.sasl.password", "s3cret");
        SiteBotConfig config = new SiteBotConfig(p);
        for (int i = 0; i < 3; i++) {
            assertEquals("CONNECTED", connectOnce(config));
        }
        assertEquals(List.of(fingerprint(_client)), _connections.get(0).fingerprints);
        assertEquals(List.of(), _connections.get(1).fingerprints);
        assertEquals(List.of(), _connections.get(2).fingerprints);
    }

    @Test
    public void unusableCertificateFailsClosed() throws Exception {
        startTlsIrcd(ClientAuth.WANT, false);
        Properties p = external(true);
        p.setProperty("server.1.ssl.client_cert", _dir.resolve("missing.pem").toString());
        assertEquals("SASL_FAILED", connectOnce(p));
        assertEquals(0, _connections.size());

        // not required: connected without SASL and without a certificate
        p.setProperty("server.1.sasl.required", "false");
        assertEquals("CONNECTED", connectOnce(p));
        assertNoSasl(_connections.get(0));
        assertEquals(List.of(), _connections.get(0).fingerprints);
    }

    @Test
    public void serverRefusingTheCertificateIsAFailedAttempt() throws Exception {
        startTlsIrcd(ClientAuth.REFUSE, false);
        // not an exception, which would stop the bot. TLS 1.3 usually reports it after the handshake, during SASL,
        // but the connection can also break before that
        SiteBot bot = newBot(new SiteBotConfig(external(true)));
        for (int i = 0; i < 3; i++) {
            String outcome = attempt(bot);
            assertTrue(List.of("SASL_FAILED", "CONNECTION_FAILED").contains(outcome), outcome);
        }
        // required: never without the certificate
        assertEquals(0, _connections.size());
    }

    @Test
    public void refusedCertificateIsLeftOutOnceWhenNotRequired() throws Exception {
        for (ClientAuth auth : new ClientAuth[]{ClientAuth.REFUSE, ClientAuth.REFUSE_TLS12, ClientAuth.CLOSE}) {
            _connections.clear();
            startTlsIrcd(auth, false);
            SiteBot bot = newBot(new SiteBotConfig(external(false)));
            try {
                List<String> warnings = new CopyOnWriteArrayList<>();
                // the session after the one without SASL tries the certificate again
                for (int round = 1; round <= 2; round++) {
                    warnings.clear();
                    assertEquals("CONNECTION_FAILED", logged(warnings, () -> attempt(bot)), auth.toString());
                    assertEquals(1, warnings.size(), warnings.toString());
                    assertTrue(warnings.get(0).contains("without SASL and without the client certificate"),
                            warnings.toString());
                    assertEquals("CONNECTED", attempt(bot), auth.toString());
                    assertEquals(round, _connections.size());
                    assertEquals(List.of(), _connections.get(round - 1).fingerprints);
                    assertNoSasl(_connections.get(round - 1));
                    close(bot);
                }
            } finally {
                close(bot);
                _ircd.close();
                _thread.join(5000);
            }
        }
    }

    @Test
    public void serverThatNeedsACertificateDoesNotStopTheBot() throws Exception {
        // required=false and no certificate on this attempt: the connection breaks, that must not be an exception
        startTlsIrcd(ClientAuth.NEED, false);
        Properties p = external(false);
        p.setProperty("server.1.sasl.mechanism", "");
        assertEquals("CONNECTION_FAILED", connectOnce(p));
    }

    @Test
    public void closeDuringSaslIsASaslFailureWhenRequired() throws Exception {
        startTlsIrcd(ClientAuth.CLOSE, false);
        assertEquals("SASL_FAILED", connectOnce(external(true)));
    }

    @Test
    public void closeWithoutSaslIsAFailedConnection() throws Exception {
        _auth = ClientAuth.CLOSE;
        startIrcd(new ServerSocket());
        Properties p = plain("", "");
        p.setProperty("server.1.sasl.username", "");
        List<String> warnings = new CopyOnWriteArrayList<>();
        assertEquals("CONNECTION_FAILED", logged(warnings, () -> connectOnce(p)));
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("before registration completed"), warnings.toString());
    }

    @Test
    public void forgottenMechanismSkipsTheServer() throws Exception {
        startTlsIrcd(ClientAuth.WANT, false);
        Properties p = external(true);
        p.setProperty("server.1.sasl.mechanism", "");
        assertEquals("SASL_FAILED", connectOnce(p));
        assertEquals(0, _connections.size());
        p.setProperty("server.1.sasl.required", "false");
        assertEquals("CONNECTED", connectOnce(p));
        assertNoSasl(_connections.get(0));
    }

    @Test
    public void keyMustBelongToTheCertificate() throws Exception {
        KeyStore[] stores = {_client, generate("rsa2", "RSA", "2048"), generate("ec1", "EC", "256"),
                generate("ec2", "EC", "256"), generate("ed1", "Ed25519", null), generate("ed2", "Ed25519", null)};
        for (KeyStore key : stores) {
            for (KeyStore certificate : stores) {
                String content = pemKey(key) + pemCertificate(certificate);
                if (key == certificate) {
                    assertNotNull(ClientCertificate.load(write("pair.pem", content)).getPrivateKey("client"));
                } else {
                    assertUnusable("does not belong to the certificate", content);
                }
            }
        }
    }

    @Test
    public void unverifiedTlsWarningNamesTheRisk() throws Exception {
        startTlsIrcd(ClientAuth.WANT, false);
        for (String mechanism : new String[]{"SCRAM-SHA-256", "PLAIN", "EXTERNAL"}) {
            Properties p = external(true);
            p.setProperty("server.1.ssl.fingerprint", "");
            p.setProperty("server.1.sasl.allow_insecure_tls", "true");
            p.setProperty("server.1.sasl.mechanism", mechanism);
            p.setProperty("server.1.sasl.username", "drftpd");
            p.setProperty("server.1.sasl.password", "s3cret");
            List<String> warnings = new CopyOnWriteArrayList<>();
            assertEquals("CONNECTED", logged(warnings, () -> connectOnce(p)));
            String all = String.join("\n", warnings);
            assertTrue(all.contains("man in the middle"), all);
            assertEquals(mechanism.startsWith("SCRAM"), all.contains("guess the SASL password offline"), all);
            assertFalse(all.contains("s3cret"), all);
        }
    }

    @Test
    public void certificateWithEveryKindOfTrust() throws Exception {
        startTlsIrcd(ClientAuth.NEED, false);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        trusted.setCertificateEntry("srv", _server.getCertificate("srv"));
        tmf.init(trusted);
        X509TrustManager trust = (X509TrustManager) tmf.getTrustManagers()[0];
        for (TlsTrust mode : new TlsTrust[]{TlsTrust.VERIFIED, TlsTrust.PINNED, TlsTrust.UNVERIFIED}) {
            _connections.clear();
            ServerConfig sc = new ServerConfig(1, HOST, _ircd.getLocalPort(), "", true, trust, null, null, true, false,
                    mode == TlsTrust.UNVERIFIED, null, mode == TlsTrust.PINNED ? fingerprint(_server) : null,
                    "EXTERNAL", _pem.toString());
            assertEquals(mode, sc.getTlsTrust());
            try (SSLSocket s = (SSLSocket) sc.getSocketFactory(sc.loadClientCert()).createSocket(HOST, sc.getPort())) {
                s.setSoTimeout(10000);
                s.startHandshake();
                s.getOutputStream().write("WHOIS x\r\n".getBytes(StandardCharsets.US_ASCII));
                assertTrue(s.getInputStream().read() > 0);
            }
            assertEquals(List.of(fingerprint(_client)), _connections.get(0).fingerprints, mode.toString());
        }
    }

    @Test
    public void certificateFiles() throws Exception {
        String key = pemKey(_client);
        String certificate = pemCertificate(_client);
        // the order does not matter, nor does text around the blocks
        assertEquals(_client.getCertificate("srv"), ClientCertificate.load(write("order.pem",
                "subject=CN = bot\n" + certificate + "\n" + key)).getCertificateChain("client")[0]);

        KeyStore expired = SiteBotTlsVerificationTest.generate(_dir, "expired", "CN=bot", "SAN=dns:bot",
                "-startdate", "-10d");
        KeyStore future = SiteBotTlsVerificationTest.generate(_dir, "future", "CN=bot", "SAN=dns:bot",
                "-startdate", "+10d");
        assertUnusable("has expired", pemKey(expired) + pemCertificate(expired));
        assertUnusable("not valid yet", pemKey(future) + pemCertificate(future));
        assertUnusable("contains no private key", certificate);
        assertUnusable("contains no certificate", key);
        assertUnusable("contains no certificate", "");
        assertUnusable("is encrypted", certificate + key.replace("PRIVATE", "ENCRYPTED PRIVATE"));
        assertUnusable("cannot be parsed", certificate + key.replace("PRIVATE KEY-----\n", "PRIVATE KEY-----\n!"));
        assertUnusable("cannot be used", key + certificate.replace("CERTIFICATE-----\nM", "CERTIFICATE-----\n"));
        TlsConfigException e = assertThrows(TlsConfigException.class,
                () -> ClientCertificate.load(_dir.resolve("missing.pem")));
        assertTrue(e.getMessage().contains("does not exist"), e.getMessage());
        // a directory
        assertThrows(TlsConfigException.class, () -> ClientCertificate.load(_dir));
    }

    @Test
    public void scramLogin() throws Exception {
        startIrcd(new ServerSocket());
        for (String mechanism : new String[]{"SCRAM-SHA-256", "SCRAM-SHA-512"}) {
            _connections.clear();
            assertEquals("CONNECTED", connectOnce(plain(mechanism, "s3cret")));
            List<String> lines = _connections.get(0).lines;
            assertTrue(lines.contains("AUTHENTICATE " + mechanism), lines.toString());
            assertEquals(List.of("AUTHENTICATE +", "CAP END", "WHOIS drftpd"),
                    lines.subList(lines.size() - 3, lines.size()));
            assertEquals("SASL_FAILED", connectOnce(plain(mechanism, "wrong")));
            assertEquals("QUIT :SASL authentication failed", waitForLast(_connections.get(1)));
        }
    }

    @Test
    public void invalidMechanismSendsNoSasl() throws Exception {
        startIrcd(new ServerSocket());
        Properties p = plain("SCRAM-SHA-1", "s3cret");
        assertEquals("SASL_FAILED", connectOnce(p));
        assertEquals(0, _connections.size());
        p.setProperty("server.1.sasl.required", "false");
        assertEquals("CONNECTED", connectOnce(p));
        assertNoSasl(_connections.get(0));
    }

    private static String waitForLast(Connection c) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!c.lines.get(c.lines.size() - 1).startsWith("QUIT") && System.nanoTime() < end) {
            Thread.sleep(10);
        }
        return c.lines.get(c.lines.size() - 1);
    }

    private static void assertNoSasl(Connection c) {
        assertEquals(List.of("NICK drftpd", "USER drftpd 8 * :drftpd", "WHOIS drftpd"), c.lines.subList(0, 3));
    }

    private static void assertUnusable(String reason, String content) throws Exception {
        Path file = write("unusable.pem", content);
        TlsConfigException e = assertThrows(TlsConfigException.class, () -> ClientCertificate.load(file), reason);
        assertTrue(e.getMessage().contains(reason) && e.getMessage().contains("unusable.pem"), e.getMessage());
    }

    private Properties plain(String mechanism, String password) {
        Properties p = SiteBotSaslConnectTest.baseProperties(_ircd.getLocalPort(), true);
        p.setProperty("server.1.sasl.mechanism", mechanism);
        p.setProperty("server.1.sasl.password", password);
        p.setProperty("server.1.sasl.allow_plaintext", "true");
        return p;
    }

    private Properties external(boolean required) throws Exception {
        Properties p = SiteBotSaslConnectTest.baseProperties(_ircd.getLocalPort(), required);
        p.setProperty("server.1.host", HOST);
        p.setProperty("server.1.use_ssl", "true");
        p.setProperty("server.1.ssl.fingerprint", fingerprint(_server));
        p.setProperty("server.1.ssl.client_cert", _pem.toString());
        p.setProperty("server.1.sasl.mechanism", "EXTERNAL");
        p.setProperty("server.1.sasl.username", "");
        p.setProperty("server.1.sasl.password", "");
        return p;
    }

    private static String connectOnce(Properties p) throws Exception {
        return connectOnce(new SiteBotConfig(p));
    }

    /** One attempt with a new bot, which is closed again. */
    private static String connectOnce(SiteBotConfig config) throws Exception {
        SiteBot bot = newBot(config);
        try {
            return attempt(bot);
        } finally {
            close(bot);
        }
    }

    private static SiteBot newBot(SiteBotConfig config) throws Exception {
        SiteBot bot = new SiteBot("unused/");
        Field field = SiteBot.class.getDeclaredField("_config");
        field.setAccessible(true);
        field.set(bot, config);
        bot.setEncoding("UTF-8");
        // never reconnects by itself
        Field terminated = SiteBot.class.getDeclaredField("_isTerminated");
        terminated.setAccessible(true);
        terminated.set(bot, true);
        bot.setDisconnected(true);
        return bot;
    }

    private static String attempt(SiteBot bot) throws Exception {
        Method connectOnce = SiteBot.class.getDeclaredMethod("connectOnce");
        connectOnce.setAccessible(true);
        return String.valueOf(connectOnce.invoke(bot));
    }

    private static void close(SiteBot bot) throws Exception {
        try {
            bot.dispose();
        } catch (NullPointerException e) {
            // was not connected
        }
        // a disposed thread still counts as connected
        Field input = SiteBot.class.getDeclaredField("_inputThread");
        input.setAccessible(true);
        input.set(bot, null);
    }

    /** Runs the attempt and collects what the bot logs at WARN and above. */
    private static String logged(List<String> lines, Callable<String> attempt) throws Exception {
        AbstractAppender appender = new AbstractAppender("SaslConnectTest", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel().isMoreSpecificThan(Level.WARN)) {
                    lines.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        appender.start();
        Logger logger = (Logger) LogManager.getLogger(SiteBot.class);
        logger.addAppender(appender);
        try {
            return attempt.call();
        } finally {
            logger.removeAppender(appender);
            appender.stop();
        }
    }

    private void startTlsIrcd(ClientAuth auth, boolean listIssuers) throws Exception {
        _auth = auth;
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(_server, STOREPASS);
        X509TrustManager trust = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType)
                    throws java.security.cert.CertificateException {
                if (auth == ClientAuth.REFUSE || auth == ClientAuth.REFUSE_TLS12) {
                    throw new java.security.cert.CertificateException("refused");
                }
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws java.security.cert.CertificateException {
                throw new java.security.cert.CertificateException("only the server side uses this");
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                try {
                    return listIssuers ? new X509Certificate[]{(X509Certificate) _server.getCertificate("srv")}
                            : new X509Certificate[0];
                } catch (java.security.KeyStoreException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), new TrustManager[]{trust}, null);
        SSLServerSocket socket = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket();
        if (auth == ClientAuth.NEED) {
            socket.setNeedClientAuth(true);
        } else {
            socket.setWantClientAuth(true);
        }
        if (auth == ClientAuth.REFUSE_TLS12) {
            socket.setEnabledProtocols(new String[]{"TLSv1.2"});
        }
        startIrcd(socket);
    }

    private void startIrcd(ServerSocket socket) throws Exception {
        _ircd = socket;
        _ircd.bind(new InetSocketAddress(InetAddress.getByName(
                socket instanceof SSLServerSocket ? HOST : InetAddress.getLoopbackAddress().getHostAddress()), 0));
        _thread = new Thread(() -> {
            while (!_ircd.isClosed()) {
                try (Socket s = _ircd.accept()) {
                    s.setSoTimeout(10000);
                    serve(s);
                } catch (Exception e) {
                    // refused by one side, or closed
                }
            }
        }, "fake-ircd");
        _thread.setDaemon(true);
        _thread.start();
    }

    private void serve(Socket s) throws Exception {
        Connection c = new Connection(new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
        if (s instanceof SSLSocket ssl) {
            ssl.startHandshake();
            try {
                c.fingerprints.add(PinnedCertificateTrustManager.fingerprint(
                        (X509Certificate) ssl.getSession().getPeerCertificates()[0]));
            } catch (SSLPeerUnverifiedException e) {
                // no client certificate
            }
        }
        if (_auth == ClientAuth.CLOSE && !(s instanceof SSLSocket && c.fingerprints.isEmpty())) {
            // read the registration first, unread data would reset the connection
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            for (String line = in.readLine(); line != null && !line.startsWith("USER "); line = in.readLine()) {
                // nothing to answer
            }
            return;
        }
        _connections.add(c);
        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        ScramTestServer scram = null;
        boolean external = false;
        int step = 0;
        boolean cap = false;
        String line;
        while ((line = in.readLine()) != null) {
            c.lines.add(line);
            if (line.equals("CAP LS 302")) {
                cap = true;
                send(s, "CAP * LS :sasl=PLAIN,EXTERNAL,SCRAM-SHA-256,SCRAM-SHA-512");
            } else if (line.equals("CAP REQ :sasl")) {
                send(s, "CAP * ACK :sasl");
            } else if (line.startsWith("AUTHENTICATE SCRAM-")) {
                scram = new ScramTestServer(line.substring("AUTHENTICATE SCRAM-".length()), "s3cret");
                sendRaw(s, "AUTHENTICATE +");
            } else if (line.equals("AUTHENTICATE EXTERNAL") || line.equals("AUTHENTICATE PLAIN")) {
                external = line.endsWith("EXTERNAL");
                sendRaw(s, "AUTHENTICATE +");
            } else if (line.equals("AUTHENTICATE +") && scram != null) {
                send(s, "903 drftpd :SASL authentication successful");
            } else if (line.startsWith("AUTHENTICATE ") && scram != null) {
                String message = new String(Base64.getDecoder().decode(line.substring(13)), StandardCharsets.UTF_8);
                String answer = step++ == 0 ? scram.serverFirst(message) : scram.serverFinal(message);
                sendRaw(s, SaslNegotiator.buildPayload(answer.getBytes(StandardCharsets.UTF_8)).get(0));
            } else if (line.startsWith("AUTHENTICATE ")) {
                boolean ok = !external || c.fingerprints.contains(fingerprint(_client));
                send(s, ok ? "903 drftpd :SASL authentication successful" : "904 drftpd :SASL authentication failed");
            } else if (line.equals("CAP END") || line.startsWith("USER ") && !cap) {
                send(s, "001 drftpd :Welcome");
                send(s, "004 drftpd fake.ircd fake-1.0 iow ovb");
            } else if (line.startsWith("WHOIS ")) {
                send(s, "311 drftpd drftpd drftpd test.host * :drftpd");
                send(s, "318 drftpd drftpd :End of /WHOIS list.");
            } else if (line.startsWith("QUIT")) {
                return;
            }
        }
    }

    private static void send(Socket s, String line) throws Exception {
        sendRaw(s, ":fake.ircd " + line);
    }

    private static void sendRaw(Socket s, String line) throws Exception {
        OutputStream out = s.getOutputStream();
        out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static String fingerprint(KeyStore ks) throws Exception {
        return PinnedCertificateTrustManager.fingerprint((X509Certificate) ks.getCertificate("srv"));
    }

    private static KeyStore generate(String name, String algorithm, String size) throws Exception {
        Path file = _dir.resolve(name + ".p12");
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "srv", "-keyalg", algorithm, "-dname", "CN=bot", "-validity", "2",
                "-storetype", "PKCS12", "-keystore", file.toString(), "-storepass", new String(STOREPASS), "-noprompt"));
        if (size != null) {
            cmd.addAll(List.of("-keysize", size));
        }
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), output);
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file)) {
            ks.load(in, STOREPASS);
        }
        return ks;
    }

    private static String pemKey(KeyStore ks) throws Exception {
        return pem("PRIVATE KEY", ks.getKey("srv", STOREPASS).getEncoded());
    }

    private static String pemCertificate(KeyStore ks) throws Exception {
        return pem("CERTIFICATE", ks.getCertificate("srv").getEncoded());
    }

    private static String pem(String label, byte[] der) {
        return "-----BEGIN " + label + "-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der)
                + "\n-----END " + label + "-----\n";
    }

    private static Path write(String name, String content) throws Exception {
        return Files.writeString(_dir.resolve(name), content);
    }
}
