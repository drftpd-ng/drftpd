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

import org.drftpd.common.network.SSLGetContext;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

/**
 * Checks that the master's TLS certificates can be read and don't expire soon: the one for FTP clients
 * (ssl.keystore.*) and the one for the slaves (slavemanager.ssl.*). Passwords are never part of a message.
 */
final class TlsCheck {

    static final String NAME = "tls";

    /** A certificate that expires within this time gives a WARN. */
    static final Duration EXPIRES_SOON = Duration.ofDays(30);

    private static final String SLAVE_PREFIX = "slavemanager.ssl.";

    private TlsCheck() {
    }

    /**
     * @param cfg        master.conf
     * @param tlsEnabled whether the TLS setup for FTP clients worked at startup; when it fails the master runs on
     *                   without TLS and only the log says so
     */
    static List<CheckResult> run(Properties cfg, boolean tlsEnabled, Instant now) {
        List<CheckResult> results = new ArrayList<>();
        if (!tlsEnabled) {
            results.add(CheckResult.fail(NAME, "TLS for FTP clients is off, it could not be set up at startup"
                    + " (see \"Couldn't load SSLContext\" in the log)"));
        }
        results.addAll(keystore("FTP clients", SSLGetContext.getKeystorePath(cfg),
                SSLGetContext.getKeystorePassword(cfg), now));

        String slaveKeystore = cfg.getProperty(SLAVE_PREFIX + "keystore.path", "").trim();
        String slaveCertificate = cfg.getProperty(SLAVE_PREFIX + "certificate", "").trim();
        if (!slaveKeystore.isEmpty()) {
            results.addAll(keystore("slaves", slaveKeystore,
                    cfg.getProperty(SLAVE_PREFIX + "keystore.password", ""), now));
        } else if (!slaveCertificate.isEmpty()) {
            results.add(pemFile("slaves", slaveCertificate, now));
        }
        return results;
    }

    private static List<CheckResult> keystore(String usedFor, String path, String password, Instant now) {
        List<CheckResult> results = new ArrayList<>();
        try {
            KeyStore keystore = KeyStore.getInstance(new File(path), password.toCharArray());
            for (String alias : Collections.list(keystore.aliases())) {
                // only our own keys: a trusted CA in the same file is not what clients see
                if (keystore.isKeyEntry(alias) && keystore.getCertificate(alias) instanceof X509Certificate c) {
                    results.add(validity(usedFor, path, c, now));
                }
            }
        } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
            return List.of(CheckResult.fail(NAME, "keystore for " + usedFor + " can't be read: " + path + " ("
                    + e.getMessage() + ")"));
        }
        if (results.isEmpty()) {
            results.add(CheckResult.fail(NAME, "keystore for " + usedFor + " has no key: " + path));
        }
        return results;
    }

    private static CheckResult pemFile(String usedFor, String path, Instant now) {
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            Certificate certificate = CertificateFactory.getInstance("X.509").generateCertificate(in);
            return validity(usedFor, path, (X509Certificate) certificate, now);
        } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
            return CheckResult.fail(NAME, "certificate for " + usedFor + " can't be read: " + path + " ("
                    + e.getMessage() + ")");
        }
    }

    static CheckResult validity(String usedFor, String path, X509Certificate certificate, Instant now) {
        Instant from = certificate.getNotBefore().toInstant();
        Instant until = certificate.getNotAfter().toInstant();
        String what = "certificate for " + usedFor + " (" + path + ") ";
        if (now.isBefore(from)) {
            return CheckResult.fail(NAME, what + "is only valid from " + day(from) + ", is the clock right?");
        }
        if (!now.isBefore(until)) {
            return CheckResult.fail(NAME, what + "expired on " + day(until));
        }
        if (!now.plus(EXPIRES_SOON).isBefore(until)) {
            return CheckResult.warn(NAME, what + "expires on " + day(until));
        }
        return CheckResult.ok(NAME, what + "is valid until " + day(until));
    }

    private static String day(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC).toLocalDate().toString();
    }
}
