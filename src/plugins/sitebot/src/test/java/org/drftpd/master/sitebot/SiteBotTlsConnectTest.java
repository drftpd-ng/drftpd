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

import org.drftpd.master.GlobalContext;
import org.drftpd.master.config.ConfigInterface;
import org.drftpd.master.sitebot.config.SiteBotConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The real connect path ({@code SiteBot.connectOnce()}) against a local TLS ircd whose certificate is
 * self-signed for another host name: the bot must refuse it before sending anything, so no password,
 * registration or SASL line ever reaches the network, and treat it as a failed connection so that it
 * moves on to the next server. A plain TCP proxy in front of the ircd records every byte the bot sends.
 */
public class SiteBotTlsConnectTest {

    private static final String HOST = "localhost";
    private static final String SERVER_PASSWORD = "serverpw-1";
    private static final String SERVER2_PASSWORD = "serverpw-2";
    private static final String SASL_PASSWORD = "saslpw-1";
    private static final String NICKSERV_PASSWORD = "nickservpw-1";

    @TempDir
    static Path _dir;

    private static KeyStore _selfSigned;

    private SSLServerSocket _ircd;
    private ServerSocket _proxy;
    private final List<Thread> _threads = new CopyOnWriteArrayList<>();
    /** every byte sent by the bot, on all connections */
    private final ByteArrayOutputStream _sent = new ByteArrayOutputStream();
    /** application data the ircd decrypted (should stay empty) */
    private final ByteArrayOutputStream _appData = new ByteArrayOutputStream();
    private final AtomicInteger _connections = new AtomicInteger();
    private final AtomicInteger _handshakesCompleted = new AtomicInteger();
    /** released when a proxied connection is fully closed */
    private final Semaphore _closed = new Semaphore(0);
    private Object _savedConfig;
    private boolean _configInstalled;

    @BeforeAll
    public static void createCertificate() throws Exception {
        _selfSigned = SiteBotTlsVerificationTest.generate(_dir, "selfsigned", "CN=wrong.example",
                "SAN=dns:wrong.example");
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (_proxy != null) {
            _proxy.close();
        }
        if (_ircd != null) {
            _ircd.close();
        }
        for (Thread t : _threads) {
            t.join(5000);
        }
        if (_configInstalled) {
            configField().set(GlobalContext.getGlobalContext(), _savedConfig);
        }
    }

    @Test
    @Timeout(60)
    public void unverifiedServerGetsNothingAndTheBotMovesOn() throws Exception {
        startIrcd();
        startProxy();
        installConfig();

        int port = _proxy.getLocalPort();
        Properties p = SiteBotSaslConnectTest.baseProperties(port, true);
        // server 1: verified by default, its self-signed certificate is not trusted
        p.setProperty("server.1.host", HOST);
        p.setProperty("server.1.use_ssl", "true");
        p.setProperty("server.1.password", SERVER_PASSWORD);
        p.setProperty("server.1.sasl.password", SASL_PASSWORD);
        // server 2: the same ircd with another certificate pinned
        p.setProperty("server.2.host", HOST);
        p.setProperty("server.2.port", Integer.toString(port));
        p.setProperty("server.2.use_ssl", "true");
        p.setProperty("server.2.password", SERVER2_PASSWORD);
        p.setProperty("server.2.ssl.fingerprint", "SHA256:" + "00".repeat(32));
        p.setProperty("services.nickserv.enable", "true");
        p.setProperty("services.nickserv.register.password", NICKSERV_PASSWORD);

        SiteBot bot = new SiteBot("unused/");
        Field config = SiteBot.class.getDeclaredField("_config");
        config.setAccessible(true);
        config.set(bot, new SiteBotConfig(p));
        bot.setEncoding("UTF-8");
        Method connectOnce = SiteBot.class.getDeclaredMethod("connectOnce");
        connectOnce.setAccessible(true);

        assertEquals("CONNECTION_FAILED", String.valueOf(connectOnce.invoke(bot)));
        assertTrue(_closed.tryAcquire(20, TimeUnit.SECONDS), "first connection not closed");
        assertEquals(SERVER_PASSWORD, bot.getPassword());

        // the next attempt goes to the next server, which is refused too (wrong pin)
        assertEquals("CONNECTION_FAILED", String.valueOf(connectOnce.invoke(bot)));
        assertTrue(_closed.tryAcquire(20, TimeUnit.SECONDS), "second connection not closed");
        assertEquals(SERVER2_PASSWORD, bot.getPassword());
        assertFalse(bot.isConnected());

        assertEquals(2, _connections.get());
        assertEquals(0, _handshakesCompleted.get());
        byte[] sent;
        synchronized (_sent) {
            sent = _sent.toByteArray();
        }
        // the bot spoke TLS (a handshake record) and nothing else
        assertTrue(sent.length > 0);
        assertEquals(0x16, sent[0]);
        String raw = new String(sent, StandardCharsets.ISO_8859_1);
        // Only strings of 5 bytes or more: the ClientHello is mostly random bytes, and a 2-byte marker such as
        // "\r\n" turned up in it by chance (about 1 run in 30), which made this test flaky.
        for (String forbidden : new String[]{SERVER_PASSWORD, SERVER2_PASSWORD, SASL_PASSWORD, NICKSERV_PASSWORD,
                "PASS ", "NICK ", "USER ", "CAP LS", "AUTHENTICATE", "IDENTIFY"}) {
            assertFalse(raw.contains(forbidden), "sent in clear: " + forbidden.trim());
        }
        synchronized (_appData) {
            assertEquals(0, _appData.size());
        }
    }

    /** A TLS ircd with the self-signed certificate, recording any application data it gets. */
    private void startIrcd() throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(_selfSigned, "changeit".toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        _ircd = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket(0, 5, InetAddress.getByName(HOST));
        start("fake-tls-ircd", () -> {
            while (!_ircd.isClosed()) {
                try (Socket s = _ircd.accept()) {
                    s.setSoTimeout(10000);
                    ((SSLSocket) s).startHandshake();
                    _handshakesCompleted.incrementAndGet();
                    copy(s.getInputStream(), null, _appData);
                } catch (Exception e) {
                    // the client refused the certificate, or the server was closed
                }
            }
        });
    }

    /** A plain TCP proxy in front of the ircd, recording the raw bytes sent by the bot. */
    private void startProxy() throws Exception {
        _proxy = new ServerSocket(0, 5, InetAddress.getByName(HOST));
        start("tls-proxy", () -> {
            while (!_proxy.isClosed()) {
                try {
                    Socket client = _proxy.accept();
                    Socket server = new Socket(InetAddress.getByName(HOST), _ircd.getLocalPort());
                    _connections.incrementAndGet();
                    client.setSoTimeout(15000);
                    server.setSoTimeout(15000);
                    start("proxy-down", () -> copy(server, client, null));
                    start("proxy-up", () -> {
                        copy(client, server, _sent);
                        _closed.release();
                    });
                } catch (Exception e) {
                    // proxy closed
                }
            }
        });
    }

    private void copy(Socket from, Socket to, ByteArrayOutputStream record) {
        try (from; to) {
            copy(from.getInputStream(), to.getOutputStream(), record);
        } catch (Exception e) {
            // connection closed
        }
    }

    private static void copy(InputStream in, OutputStream out, ByteArrayOutputStream record) {
        byte[] buf = new byte[4096];
        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (record != null) {
                    synchronized (record) {
                        record.write(buf, 0, n);
                    }
                }
                if (out != null) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            }
        } catch (Exception e) {
            // connection closed
        }
    }

    private void start(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        _threads.add(t);
        t.start();
    }

    /** connectOnce() reads the TLS cipher suites and protocols from the master config: none configured. */
    private void installConfig() throws Exception {
        SiteBotTestSupport.installUserManager();
        _savedConfig = configField().get(GlobalContext.getGlobalContext());
        configField().set(GlobalContext.getGlobalContext(), emptyConfig());
        _configInstalled = true;
    }

    static ConfigInterface emptyConfig() {
        return (ConfigInterface) Proxy.newProxyInstance(SiteBotTlsConnectTest.class.getClassLoader(),
                new Class<?>[]{ConfigInterface.class}, (proxy, method, args) -> {
                    Class<?> type = method.getReturnType();
                    if (type == boolean.class) {
                        return false;
                    }
                    if (type == int.class) {
                        return 0;
                    }
                    if (type == long.class) {
                        return 0L;
                    }
                    return null;
                });
    }

    static Field configField() throws Exception {
        Field f = GlobalContext.class.getDeclaredField("_config");
        f.setAccessible(true);
        return f;
    }
}
