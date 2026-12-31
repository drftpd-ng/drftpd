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
package org.drftpd.slave.network;

import org.drftpd.common.network.AsyncResponse;
import org.drftpd.common.slave.Connection;
import org.drftpd.common.slave.DiskStatus;
import org.drftpd.common.slave.TransferIndex;
import org.drftpd.slave.Slave;
import org.drftpd.slave.vfs.Root;
import org.drftpd.slave.vfs.RootCollection;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Abort of a transfer on a real TLS data connection. */
class TransferAbortTlsTest {

    private static final char[] PASS = "test-only-pw".toCharArray();
    private static SSLContext context;

    @TempDir
    static Path keys;

    @TempDir
    Path root;

    /** a throwaway key, like SocketCloserTest */
    @BeforeAll
    static void context() throws Exception {
        Path ks = keys.resolve("test.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process p = new ProcessBuilder(keytool, "-genkeypair", "-alias", "t", "-keyalg", "EC", "-groupname",
                "secp384r1", "-dname", "CN=localhost", "-validity", "2", "-storetype", "PKCS12", "-keystore",
                ks.toString(), "-storepass", new String(PASS), "-keypass", new String(PASS))
                .redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        assertEquals(0, p.waitFor(), "keytool failed");
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(ks)) {
            store.load(in, PASS);
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(store, PASS);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(store);
        context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
    }

    static class FileSlave extends Slave {
        private RootCollection roots;

        FileSlave() throws Exception {
            super(null);
        }

        static FileSlave create(Path dir) throws Exception {
            java.lang.reflect.Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            FileSlave slave = (FileSlave) ((sun.misc.Unsafe) f.get(null)).allocateInstance(FileSlave.class);
            slave.roots = new RootCollection(null, java.util.List.of(new Root(dir.toString()))) {
                @Override
                public File getARootFileDir(String name) {
                    return dir.toFile();
                }
            };
            return slave;
        }

        @Override
        public RootCollection getRoots() {
            return roots;
        }

        @Override
        public boolean getDownloadChecksums() {
            return false;
        }

        @Override
        public boolean getUploadChecksums() {
            return false;
        }

        @Override
        public DiskStatus getDiskStatus() {
            return null;
        }

        @Override
        public ArrayList<Transfer> getTransfersList() {
            return new ArrayList<>();
        }

        @Override
        public boolean getDownloadProgress() {
            return true; // the default, the constructor does not run
        }

        @Override
        public void removeTransfer(Transfer transfer) {
        }

        @Override
        public synchronized void sendResponse(AsyncResponse response) {
        }
    }

    /** A connected pair: the slave end accepted by the Transfer, the client end held by the test. */
    private static final class Pair implements AutoCloseable {
        private final SSLServerSocket server;
        private final SSLSocket client;
        private volatile SSLSocket accepted;

        Pair() throws Exception {
            server = (SSLServerSocket) context.getServerSocketFactory()
                    .createServerSocket(0, 1, InetAddress.getLoopbackAddress());
            client = (SSLSocket) context.getSocketFactory().createSocket();
            client.setReceiveBufferSize(4096);
            client.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort()), 5000);
            client.setSoTimeout(10_000);
        }

        Connection connection() {
            return new Connection() {
                @Override
                public Socket connect(String[] cipherSuites, String[] sslProtocols, int bufferSize)
                        throws IOException {
                    accepted = (SSLSocket) server.accept();
                    accepted.setSendBufferSize(4096);
                    accepted.startHandshake();
                    return accepted;
                }

                @Override
                public void abort() {
                }
            };
        }

        @Override
        public void close() throws IOException {
            // a plain reset of the client also frees a slave which is still stuck
            try {
                client.setSoLinger(true, 0);
                client.close();
            } finally {
                server.close();
            }
        }
    }

    private Transfer transfer(Pair pair) throws Exception {
        return new Transfer(pair.connection(), FileSlave.create(root), new TransferIndex());
    }

    private static Thread start(Runnable runnable) {
        Thread thread = new Thread(runnable);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static Thread download(Transfer transfer) {
        return start(() -> {
            try {
                transfer.sendFile("file", 'I', 0, "*@127.0.0.1");
            } catch (Exception expectedAfterAbort) {
                // the abort ends the transfer with an exception
            }
        });
    }

    /** Waits until the transfer is under way and its count has not changed for a while. */
    private static void awaitStill(Transfer transfer) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (transfer.getState() == Transfer.TRANSFER_UNKNOWN) {
            assertTrue(System.nanoTime() < deadline, "transfer never started");
            Thread.sleep(50);
        }
        long seen = -1;
        while (transfer.getTransferred() != seen) {
            assertTrue(System.nanoTime() < deadline, "transfer never stopped moving");
            seen = transfer.getTransferred();
            Thread.sleep(1000);
        }
    }

    @Test
    void abortingADownloadWhoseClientStoppedReadingReturns() throws Exception {
        Files.write(root.resolve("file"), new byte[16 * 1024 * 1024]);
        try (Pair pair = new Pair()) {
            Transfer transfer = transfer(pair);
            Thread sending = download(transfer);
            pair.client.startHandshake(); // and then not a single read
            awaitStill(transfer);

            Thread abort = start(() -> transfer.abort("test"));
            abort.join(10_000);
            sending.join(10_000);

            assertTrue(!abort.isAlive(), "abort() hangs");
            assertTrue(!sending.isAlive(), "the transfer thread hangs");
        }
    }

    @Test
    void aFinishedDownloadStillEndsWithCloseNotify() throws Exception {
        byte[] content = new byte[200_000];
        new java.util.Random(1).nextBytes(content);
        Files.write(root.resolve("file"), content);
        try (Pair pair = new Pair()) {
            Transfer transfer = transfer(pair);
            Thread sending = download(transfer);
            // read() only returns -1 after close_notify
            byte[] got = pair.client.getInputStream().readAllBytes();
            sending.join(10_000);
            assertArrayEquals(content, got);
        }
    }

    @Test
    void anAbortedUploadEndsAndKeepsWhatArrived() throws Exception {
        try (Pair pair = new Pair()) {
            Transfer transfer = transfer(pair);
            CompletableFuture<Exception> ended = new CompletableFuture<>();
            Thread receiving = start(() -> {
                try {
                    transfer.receiveFile("", 'I', "up", 0, "*@127.0.0.1");
                    ended.complete(null);
                } catch (Exception e) {
                    ended.complete(e);
                }
            });
            pair.client.startHandshake();
            pair.client.getOutputStream().write(new byte[100_000]);
            pair.client.getOutputStream().flush();
            awaitStill(transfer);

            Thread abort = start(() -> transfer.abort("test"));
            abort.join(10_000);
            receiving.join(10_000);

            assertTrue(!abort.isAlive(), "abort() hangs");
            assertTrue(!receiving.isAlive(), "the transfer thread hangs");
            assertTrue(ended.getNow(null) instanceof IOException, "ended with " + ended.getNow(null));
            assertEquals(100_000, transfer.getTransferred());
            assertEquals(100_000, Files.size(root.resolve("up")));
        }
    }
}
