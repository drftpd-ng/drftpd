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
package org.drftpd.master.commands.doctor;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TlsCheckTest {

    private static final String PASSWORD = "s3cret-pass";

    @TempDir
    static Path dir;

    private static Path keystore;

    private static X509Certificate certificate;

    @BeforeAll
    static void createKeystore() throws Exception {
        keystore = dir.resolve("drftpd.key");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "drftpd", "-keyalg", "EC", "-groupname", "secp384r1", "-dname", "CN=drftpd",
                "-validity", "100", "-storetype", "PKCS12", "-keystore", keystore.toString(), "-storepass", PASSWORD)
                .redirectErrorStream(true).redirectOutput(dir.resolve("keytool.log").toFile()).start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "keytool timed out");
        assertEquals(0, p.exitValue());
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            ks.load(in, PASSWORD.toCharArray());
        }
        certificate = (X509Certificate) ks.getCertificate("drftpd");
    }

    private static Properties config() {
        Properties cfg = new Properties();
        cfg.put("ssl.keystore.path", keystore.toString());
        cfg.put("ssl.keystore.password", PASSWORD);
        return cfg;
    }

    private static CheckResult.Level levelAt(Instant now) {
        List<CheckResult> results = TlsCheck.run(config(), true, now);
        assertEquals(1, results.size(), results.toString());
        return results.get(0).level();
    }

    @Test
    public void validityDates() {
        Instant from = certificate.getNotBefore().toInstant();
        Instant until = certificate.getNotAfter().toInstant();
        assertEquals(CheckResult.Level.FAIL, levelAt(from.minusSeconds(1)));
        assertEquals(CheckResult.Level.OK, levelAt(from));
        assertEquals(CheckResult.Level.OK, levelAt(until.minus(Duration.ofDays(30)).minusSeconds(1)));
        assertEquals(CheckResult.Level.WARN, levelAt(until.minus(Duration.ofDays(30))));
        assertEquals(CheckResult.Level.WARN, levelAt(until.minusSeconds(1)));
        assertEquals(CheckResult.Level.FAIL, levelAt(until));
    }

    @Test
    public void aKeystoreThatCannotBeReadFailsWithoutShowingThePassword() throws IOException {
        Properties wrongPassword = config();
        wrongPassword.put("ssl.keystore.password", "wr0ng-pass");
        Properties missing = config();
        missing.put("ssl.keystore.path", dir.resolve("none.key").toString());
        Properties garbage = config();
        garbage.put("ssl.keystore.path", Files.writeString(dir.resolve("garbage.key"), "not a keystore").toString());
        for (Properties cfg : List.of(wrongPassword, missing, garbage)) {
            List<CheckResult> results = TlsCheck.run(cfg, true, Instant.now());
            assertEquals(1, results.size(), results.toString());
            assertEquals(CheckResult.Level.FAIL, results.get(0).level());
            assertTrue(results.get(0).message().contains(cfg.getProperty("ssl.keystore.path")), results.toString());
            assertFalse(results.toString().contains(cfg.getProperty("ssl.keystore.password")), results.toString());
        }
    }

    @Test
    public void tlsTurnedOffAtStartupIsAFail() {
        List<CheckResult> results = TlsCheck.run(config(), false, certificate.getNotBefore().toInstant());
        assertEquals(CheckResult.Level.FAIL, results.get(0).level());
        assertEquals(CheckResult.Level.OK, results.get(1).level());
    }

    @Test
    public void theCertificateForTheSlavesIsCheckedToo() throws Exception {
        Properties cfg = config();
        cfg.put("slavemanager.ssl.keystore.path", keystore.toString());
        cfg.put("slavemanager.ssl.keystore.password", PASSWORD);
        List<CheckResult> results = TlsCheck.run(cfg, true, certificate.getNotAfter().toInstant());
        assertEquals(2, results.size(), results.toString());
        assertEquals(CheckResult.Level.FAIL, results.get(1).level());
        assertTrue(results.get(1).message().contains("slaves"));

        Path pem = Files.writeString(dir.resolve("cert.pem"), "-----BEGIN CERTIFICATE-----\n"
                + Base64.getMimeEncoder().encodeToString(certificate.getEncoded()) + "\n-----END CERTIFICATE-----\n");
        cfg = config();
        cfg.put("slavemanager.ssl.certificate", pem.toString());
        results = TlsCheck.run(cfg, true, certificate.getNotBefore().toInstant());
        assertEquals(2, results.size(), results.toString());
        assertEquals(CheckResult.Level.OK, results.get(1).level(), results.toString());
    }
}
