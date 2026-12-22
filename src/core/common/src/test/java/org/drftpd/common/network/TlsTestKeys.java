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
import org.elasticsearch.common.ssl.SslConfigurationLoader;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Keys and SSL configurations for the master &lt;-&gt; slave TLS tests, generated once per test run with
 * keytool the way genkey.sh and the slave.conf.dist recipe do it.
 */
final class TlsTestKeys {

    static final String PASSWORD = "test-password-123";

    /** Master keystore whose certificate names localhost (genkey.sh -n localhost). */
    static final Path MASTER_NAMED;
    static final Path MASTER_NAMED_PEM;
    /** Master keystore as genkey creates it by default: CN=drftpd, no host name. */
    static final Path MASTER_UNNAMED;
    static final Path MASTER_UNNAMED_PEM;
    /** Keystore of a slave, and its certificate. */
    static final Path SLAVE;
    static final Path SLAVE_PEM;
    /** PKCS12 truststore holding the slave certificate. */
    static final Path SLAVE_TRUSTSTORE;

    private static final Path DIR;
    private static final AtomicInteger PREFIXES = new AtomicInteger();

    static {
        try {
            DIR = Files.createTempDirectory("drftpd-tls-test");
            Runtime.getRuntime().addShutdownHook(new Thread(TlsTestKeys::deleteDir));
            MASTER_NAMED = generateKeystore("master-named.p12", "dns:localhost");
            MASTER_NAMED_PEM = exportPem(MASTER_NAMED, "master-named.pem");
            MASTER_UNNAMED = generateKeystore("master-unnamed.p12", null);
            MASTER_UNNAMED_PEM = exportPem(MASTER_UNNAMED, "master-unnamed.pem");
            SLAVE = generateKeystore("slave.p12", null);
            SLAVE_PEM = exportPem(SLAVE, "slave.pem");
            SLAVE_TRUSTSTORE = DIR.resolve("slave-trust.p12");
            keytool("-importcert", "-noprompt", "-alias", "slave", "-file", SLAVE_PEM.toString(),
                    "-keystore", SLAVE_TRUSTSTORE.toString(), "-storetype", "pkcs12", "-storepass", PASSWORD);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private TlsTestKeys() {
    }

    private static void deleteDir() {
        try (Stream<Path> files = Files.walk(DIR)) {
            files.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException e) {
            // best effort
        }
    }

    private static void keytool(String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "keytool");
        cmd.addAll(Arrays.asList(args));
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!proc.waitFor(60, TimeUnit.SECONDS)) {
            proc.destroyForcibly();
            throw new IOException("keytool timed out: " + cmd);
        }
        if (proc.exitValue() != 0) {
            throw new IOException("keytool failed: " + cmd);
        }
    }

    /** Same kind of keystore genkey.sh creates: PKCS12, EC secp384r1, alias drftpd, CN=drftpd. */
    private static Path generateKeystore(String name, String san) throws IOException, InterruptedException {
        Path ks = DIR.resolve(name);
        List<String> args = new ArrayList<>(Arrays.asList("-genkeypair", "-keyalg", "EC", "-groupname", "secp384r1",
                "-sigalg", "SHA384withECDSA", "-alias", "drftpd", "-dname", "CN=drftpd", "-keypass", PASSWORD,
                "-keystore", ks.toString(), "-storetype", "pkcs12", "-storepass", PASSWORD, "-validity", "2"));
        if (san != null) {
            args.add("-ext");
            args.add("SAN=" + san);
        }
        keytool(args.toArray(new String[0]));
        return ks;
    }

    /** Like the slave.conf.dist recipe: keytool -exportcert -rfc */
    private static Path exportPem(Path ks, String name) throws IOException, InterruptedException {
        Path pem = DIR.resolve(name);
        keytool("-exportcert", "-rfc", "-alias", "drftpd", "-keystore", ks.toString(), "-storepass", PASSWORD,
                "-file", pem.toString());
        return pem;
    }

    /** Reads settings from Properties, like the master and slave loaders do. Lists are comma separated. */
    private static class Loader extends SslConfigurationLoader {
        private final Properties _props;

        Loader(String prefix, Properties props) {
            super(prefix);
            _props = props;
        }

        @Override
        protected String getSettingAsString(String key) {
            return _props.getProperty(key);
        }

        @Override
        protected char[] getSecureSetting(String key) {
            return null;
        }

        @Override
        protected List<String> getSettingAsList(String key) {
            String value = _props.getProperty(key);
            return value == null ? null : Arrays.asList(value.split(","));
        }
    }

    /**
     * @param keyValues setting names without prefix (e.g. verification_mode) and their values
     */
    static SslConfiguration config(String... keyValues) {
        String prefix = "test" + PREFIXES.incrementAndGet() + ".ssl.";
        Properties p = new Properties();
        // protocols and ciphers as in the shipped master.conf.dist and slave.conf.dist
        p.setProperty(prefix + "supported_protocols", "TLSv1.3");
        p.setProperty(prefix + "cipher_suites",
                "TLS_AES_128_GCM_SHA256,TLS_AES_256_GCM_SHA384,TLS_CHACHA20_POLY1305_SHA256");
        for (int i = 0; i < keyValues.length; i += 2) {
            p.setProperty(prefix + keyValues[i], keyValues[i + 1]);
        }
        return new Loader(prefix, p).load(Paths.get(""));
    }

    /** keystore.path and keystore.password settings for a keystore. */
    static String[] keystore(Path ks, String... more) {
        String[] r = Arrays.copyOf(new String[]{"keystore.path", ks.toString(), "keystore.password", PASSWORD},
                4 + more.length);
        System.arraycopy(more, 0, r, 4, more.length);
        return r;
    }
}
