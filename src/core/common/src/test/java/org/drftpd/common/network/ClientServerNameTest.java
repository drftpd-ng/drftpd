/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.common.network;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.StandardConstants;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FTP clients that send an IPv6 address as the TLS server name can connect, see {@link ClientServerName}.
 */
class ClientServerNameTest {

    private static final List<String> REFUSED = List.of("TLSv1.2 ::1 refused", "TLSv1.2 2001:db8::5 refused",
            "TLSv1.2 127.0.0.1 ok", "TLSv1.2 ftp.example.org ok", "TLSv1.3 ::1 refused",
            "TLSv1.3 2001:db8::5 refused", "TLSv1.3 127.0.0.1 ok", "TLSv1.3 ftp.example.org ok");

    @Test
    @Timeout(90)
    void addressAsServerNameIsAccepted() throws Exception {
        assertEquals(List.of("TLSv1.2 ::1 ok", "TLSv1.2 2001:db8::5 ok", "TLSv1.2 127.0.0.1 ok",
                "TLSv1.2 ftp.example.org ok", "TLSv1.3 ::1 ok", "TLSv1.3 2001:db8::5 ok", "TLSv1.3 127.0.0.1 ok",
                "TLSv1.3 ftp.example.org ok"), runServer("ignore"));
    }

    /** What Java does by itself. If this fails, a newer Java no longer needs {@link ClientServerName}. */
    @Test
    @Timeout(90)
    void javaRefusesAnIPv6AddressByItself() throws Exception {
        assertEquals(REFUSED, runServer("default"));
    }

    @Test
    @Timeout(90)
    void aValueSetByTheOperatorIsKept() throws Exception {
        assertEquals(REFUSED, runServer("ignore", "-D" + ClientServerName.PROPERTY + "="));
        assertEquals(REFUSED, runServer("ignore", "-D" + ClientServerName.PROPERTY + "=status_request"));
    }

    /** Java reads the setting once, so each case has its own JVM. */
    private static List<String> runServer(String mode, String... jvmOptions) throws Exception {
        Path out = Files.createTempFile("drftpd-server-name", ".txt");
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
            cmd.addAll(List.of(jvmOptions));
            cmd.addAll(List.of("-cp", System.getProperty("java.class.path"), Handshakes.class.getName(), mode,
                    TlsTestKeys.MASTER_UNNAMED.toString()));
            Process proc = new ProcessBuilder(cmd)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(out.toFile()).start();
            try {
                assertTrue(proc.waitFor(60, TimeUnit.SECONDS), "timed out");
            } finally {
                proc.destroyForcibly();
            }
            return Files.readAllLines(out);
        } finally {
            Files.deleteIfExists(out);
        }
    }

    /** One connection for each TLS version and server name, with the result as seen by the server. */
    static final class Handshakes {

        public static void main(String[] args) throws Exception {
            if (args[0].equals("ignore")) {
                ClientServerName.ignore();
            }
            KeyStore keys = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(Path.of(args[1]))) {
                keys.load(in, TlsTestKeys.PASSWORD.toCharArray());
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keys, TlsTestKeys.PASSWORD.toCharArray());
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(kmf.getKeyManagers(), new TrustManager[]{new TrustAll()}, null);

            InetAddress loopback = InetAddress.getLoopbackAddress();
            try (SSLServerSocket listener = (SSLServerSocket) context.getServerSocketFactory()
                    .createServerSocket(0, 5, loopback)) {
                for (String protocol : List.of("TLSv1.2", "TLSv1.3")) {
                    for (String name : List.of("::1", "2001:db8::5", "127.0.0.1", "ftp.example.org")) {
                        Thread client = Thread.ofPlatform().daemon().start(
                                () -> connect(context, loopback, listener.getLocalPort(), protocol, name));
                        String result;
                        try (SSLSocket socket = (SSLSocket) listener.accept()) {
                            socket.setSoTimeout(10000);
                            socket.startHandshake();
                            result = "ok";
                        } catch (IOException e) {
                            result = String.valueOf(e.getMessage()).contains("Illegal server name") ? "refused" : e.toString();
                        }
                        client.join(10000);
                        System.out.println(protocol + " " + name + " " + result);
                    }
                }
            }
        }

        private static void connect(SSLContext context, InetAddress host, int port, String protocol, String name) {
            try (Socket plain = new Socket(host, port);
                 SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(plain, null, port, true)) {
                socket.setSoTimeout(10000);
                SSLParameters params = socket.getSSLParameters();
                params.setProtocols(new String[]{protocol});
                params.setServerNames(List.of(new RawServerName(name)));
                socket.setSSLParameters(params);
                socket.startHandshake();
                socket.getInputStream().read();
            } catch (IOException e) {
                // the server prints the result
            }
        }
    }

    /** SNIHostName refuses an IPv6 address, FTP clients send it all the same */
    private static final class RawServerName extends SNIServerName {
        RawServerName(String name) {
            super(StandardConstants.SNI_HOST_NAME, name.getBytes(StandardCharsets.US_ASCII));
        }
    }

    private static final class TrustAll extends X509ExtendedTrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
