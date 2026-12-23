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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

/**
 * Optional check of the other site's certificate on the TLS data connections where DrFTPD is the TLS
 * <b>client</b>: SSCN ON / CPSV, used for FXP between two sites (issue #756).
 * <p>
 * Keys, in master.conf and slave.conf (same names on both sides):
 * <ul>
 * <li>{@code ssl.data.verification_mode}: {@code none} (default, every certificate is accepted, as
 * before) or {@code certificate};</li>
 * <li>{@code ssl.data.fingerprint.N}: SHA-256 fingerprints of the accepted certificates (same formats as
 * {@code SITE SLAVE <name> SET fingerprint});</li>
 * <li>{@code ssl.data.certificate_authorities.N}: PEM files of the CAs whose certificates are accepted.</li>
 * </ul>
 * With {@code certificate}, a certificate is accepted when its fingerprint is pinned, or when its chain is
 * valid (dates included) up to one of the configured CAs. A pinned certificate is accepted whatever its
 * dates, like the slave pins and the sitebot pins. The host name is never checked: FXP peers are given by
 * IP address (PORT / PASV replies), so there is no name to check against.
 * <p>
 * Only {@code checkServerTrusted} changes. When DrFTPD is the TLS server, a client certificate is only asked
 * for in AUTH TLS, with ssl.client_auth in master.conf. {@code checkClientTrusted} accepts every certificate:
 * the login compares its fingerprint with those on the account (ClientCertificate in the master).
 */
public final class DataTlsPeerCheck {

    private static final Logger logger = LogManager.getLogger(DataTlsPeerCheck.class);

    public static final String PREFIX = "ssl.data.";

    public static final String VERIFICATION_MODE_KEY = PREFIX + "verification_mode";

    public static final String FINGERPRINT_KEY = PREFIX + "fingerprint";

    public static final String CERTIFICATE_AUTHORITIES_KEY = PREFIX + "certificate_authorities";

    private static final String SHA256_PREFIX = "SHA256:";

    private static final int MAX_LOGGED_TEXT = 256;

    /** Thrown at startup when an ssl.data.* key is invalid: the master or the slave must not start. */
    public static final class ConfigException extends IllegalArgumentException {
        public ConfigException(String message) {
            super(message);
        }

        public ConfigException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private DataTlsPeerCheck() {
    }

    /**
     * The trust manager the data connections have always used: it accepts every certificate.
     * getAcceptedIssuers() is empty and not null: the master sends that list to FTP clients when it asks them
     * for a certificate (ssl.client_auth), an empty one meaning any issuer.
     */
    static TrustManager trustAll() {
        return new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }

            public void checkClientTrusted(X509Certificate[] certs, String authType) {
            }

            public void checkServerTrusted(X509Certificate[] certs, String authType) {
            }
        };
    }

    /**
     * Reads and validates the ssl.data.* keys.
     *
     * @param cfg      master.conf or slave.conf, may be null (nothing configured)
     * @param baseDir  directory a relative CA path is resolved against, null for the working directory
     * @param confName "master.conf" or "slave.conf", for the messages
     * @return the trust manager for the data connections: {@link #trustAll()} when the check is off
     * @throws ConfigException when a key is invalid; the message names the key
     */
    public static TrustManager fromConfig(Properties cfg, Path baseDir, String confName) {
        if (cfg == null) {
            return trustAll();
        }
        checkKnownKeys(cfg, confName);
        String mode = cfg.getProperty(VERIFICATION_MODE_KEY);
        List<String> fingerprints = listed(cfg, FINGERPRINT_KEY, confName);
        List<String> cas = listed(cfg, CERTIFICATE_AUTHORITIES_KEY, confName);
        boolean listsSet = !fingerprints.isEmpty() || !cas.isEmpty();

        String m = mode == null ? null : mode.trim().toLowerCase(Locale.ROOT);
        if (m == null) {
            if (listsSet) {
                throw new ConfigException(VERIFICATION_MODE_KEY + " is not set in " + confName + " but "
                        + (fingerprints.isEmpty() ? CERTIFICATE_AUTHORITIES_KEY : FINGERPRINT_KEY)
                        + ".1 is: set " + VERIFICATION_MODE_KEY + "=certificate to check the certificate of the "
                        + "other site, or remove the " + PREFIX + "* lines");
            }
            return trustAll();
        }
        switch (m) {
            case "none" -> {
                if (listsSet) {
                    logger.warn("{}=none in {}: {}.N and {}.N are ignored, the certificate of the other site "
                            + "on SSCN / CPSV data connections is not checked", VERIFICATION_MODE_KEY, confName,
                            FINGERPRINT_KEY, CERTIFICATE_AUTHORITIES_KEY);
                }
                return trustAll();
            }
            case "certificate" -> {
                // handled below
            }
            case "full" -> throw new ConfigException(VERIFICATION_MODE_KEY + "=full is not supported in "
                    + confName + ": FXP peers are given by IP address, there is no host name to check. Use "
                    + "certificate with " + FINGERPRINT_KEY + ".N (or " + CERTIFICATE_AUTHORITIES_KEY + ".N)");
            default -> throw new ConfigException(VERIFICATION_MODE_KEY + " in " + confName + " is '" + mode.trim()
                    + "', expected none or certificate");
        }
        if (!listsSet) {
            throw new ConfigException(VERIFICATION_MODE_KEY + "=certificate in " + confName + " needs "
                    + FINGERPRINT_KEY + ".1 or " + CERTIFICATE_AUTHORITIES_KEY + ".1: the host name of an FXP "
                    + "peer is not checked, so the JDK's public CAs would accept any site's certificate");
        }

        Set<String> pins = new LinkedHashSet<>();
        for (int i = 0; i < fingerprints.size(); i++) {
            String canonical = canonicalFingerprint(fingerprints.get(i));
            if (canonical == null) {
                throw new ConfigException(FINGERPRINT_KEY + "." + (i + 1) + " in " + confName + " is '"
                        + fingerprints.get(i).trim() + "', expected a SHA-256 fingerprint (64 hex digits, "
                        + "optionally SHA256: and colons between bytes)");
            }
            pins.add(canonical);
        }

        X509ExtendedTrustManager caTrust = null;
        int caCount = 0;
        if (!cas.isEmpty()) {
            try {
                KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
                ks.load(null, null);
                for (int i = 0; i < cas.size(); i++) {
                    String key = CERTIFICATE_AUTHORITIES_KEY + "." + (i + 1);
                    for (X509Certificate ca : readCertificates(key, cas.get(i).trim(), baseDir, confName)) {
                        ks.setCertificateEntry("ca" + (caCount++), ca);
                    }
                }
                TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                tmf.init(ks);
                for (TrustManager tm : tmf.getTrustManagers()) {
                    if (tm instanceof X509ExtendedTrustManager x) {
                        caTrust = x;
                        break;
                    }
                }
            } catch (GeneralSecurityException | IOException e) {
                throw new ConfigException("Unable to load " + CERTIFICATE_AUTHORITIES_KEY + ".N in " + confName
                        + ": " + e.getMessage(), e);
            }
            if (caTrust == null) {
                throw new ConfigException("Unable to load " + CERTIFICATE_AUTHORITIES_KEY + ".N in " + confName
                        + ": no X509 trust manager");
            }
        }
        return new Verifying(Collections.unmodifiableSet(pins), caTrust, caCount, confName);
    }

    /** @return true when the trust manager checks the other site's certificate */
    static boolean isChecking(TrustManager tm) {
        return tm instanceof Verifying;
    }

    /** @return a short description for the startup log */
    static String describe(TrustManager tm) {
        if (tm instanceof Verifying v) {
            return "checked (" + v._pins.size() + " pinned fingerprint(s), " + v._caCount + " CA certificate(s))";
        }
        return "not checked (" + VERIFICATION_MODE_KEY + " is none)";
    }

    /** Every ssl.data.* key must be one we know: a typo must not silently leave the check off. */
    private static void checkKnownKeys(Properties cfg, String confName) {
        for (String name : cfg.stringPropertyNames()) {
            if (!name.startsWith(PREFIX)) {
                continue;
            }
            if (name.equals(VERIFICATION_MODE_KEY) || isListedKey(name, FINGERPRINT_KEY)
                    || isListedKey(name, CERTIFICATE_AUTHORITIES_KEY)) {
                continue;
            }
            throw new ConfigException("Unknown key " + name + " in " + confName + ": the known " + PREFIX
                    + "* keys are " + VERIFICATION_MODE_KEY + ", " + FINGERPRINT_KEY + ".N and "
                    + CERTIFICATE_AUTHORITIES_KEY + ".N (N = 1, 2, ...)");
        }
    }

    private static boolean isListedKey(String name, String key) {
        return name.startsWith(key + ".") && name.substring(key.length() + 1).matches("[1-9][0-9]{0,4}");
    }

    /** key.1, key.2, ...: a gap (key.1 and key.3 without key.2) or an empty value is an error. */
    private static List<String> listed(Properties cfg, String key, String confName) {
        List<String> values = new ArrayList<>();
        int n = 0;
        for (String name : cfg.stringPropertyNames()) {
            if (isListedKey(name, key)) {
                n = Math.max(n, Integer.parseInt(name.substring(key.length() + 1)));
            }
        }
        for (int i = 1; i <= n; i++) {
            String v = cfg.getProperty(key + "." + i);
            if (v == null) {
                throw new ConfigException(key + "." + n + " is set in " + confName + " but " + key + "." + i
                        + " is missing: number them 1, 2, 3 without gaps");
            }
            if (v.isBlank()) {
                throw new ConfigException(key + "." + i + " in " + confName + " is empty");
            }
            values.add(v);
        }
        return values;
    }

    private static Collection<X509Certificate> readCertificates(String key, String path, Path baseDir,
                                                                String confName) {
        Path file;
        try {
            file = baseDir == null ? Paths.get(path) : baseDir.resolve(path);
        } catch (InvalidPathException e) {
            // e.g. a config\fxp-ca.pem on Windows: a single backslash is an escape in a .conf file
            throw new ConfigException(key + " in " + confName + " is not a valid file name: '" + printable(path)
                    + "' (use / or \\\\ between directories, a single \\ is an escape)", e);
        }
        List<X509Certificate> certs = new ArrayList<>();
        try (InputStream in = Files.newInputStream(file)) {
            for (Certificate c : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                if (c instanceof X509Certificate x) {
                    certs.add(x);
                }
            }
        } catch (IOException e) {
            throw new ConfigException(key + " in " + confName + ": cannot read '" + path + "' ("
                    + e.getClass().getSimpleName() + ": " + e.getMessage() + ")", e);
        } catch (CertificateException e) {
            throw new ConfigException(key + " in " + confName + ": '" + path + "' is not a PEM certificate ("
                    + e.getMessage() + ")", e);
        }
        if (certs.isEmpty()) {
            throw new ConfigException(key + " in " + confName + ": '" + path + "' holds no certificate");
        }
        for (X509Certificate c : certs) {
            try {
                c.checkValidity();
            } catch (CertificateException e) {
                throw new ConfigException(key + " in " + confName + ": the certificate in '" + path + "' ("
                        + c.getSubjectX500Principal().getName() + ") is not valid now: " + e.getMessage(), e);
            }
        }
        return certs;
    }

    /**
     * Same formats as SITE SLAVE &lt;name&gt; SET fingerprint and server.N.ssl.fingerprint: optional
     * SHA256: / SHA-256: prefix, any case, colons or spaces between bytes.
     *
     * @return SHA256:&lt;64 uppercase hex digits&gt;, or null if the value is not a SHA-256 fingerprint
     */
    static String canonicalFingerprint(String input) {
        String f = input == null ? "" : input.trim().toUpperCase(Locale.ROOT);
        if (f.startsWith(SHA256_PREFIX)) {
            f = f.substring(SHA256_PREFIX.length());
        } else if (f.startsWith("SHA-256:")) {
            f = f.substring("SHA-256:".length());
        }
        f = f.replace(":", "").replace(" ", "");
        return f.matches("[0-9A-F]{64}") ? SHA256_PREFIX + f : null;
    }

    /** @return SHA256:&lt;64 uppercase hex digits&gt; of the certificate */
    static String fingerprint(X509Certificate cert) throws CertificateEncodingException {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
            return SHA256_PREFIX + HexFormat.of().withUpperCase().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            // Every Java platform is required to support SHA-256
            throw new IllegalStateException(e);
        }
    }

    /**
     * Text from the other site's certificate (or a path), safe to log: control characters (a line feed would
     * start a forged log line), invisible and unassigned characters become '?', and it is cut to
     * {@link #MAX_LOGGED_TEXT} characters.
     */
    static String printable(String text) {
        StringBuilder sb = new StringBuilder();
        int kept = 0;
        for (int i = 0; i < text.length(); kept++) {
            if (kept == MAX_LOGGED_TEXT) {
                return sb.append("...").toString();
            }
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            boolean shown = switch (Character.getType(cp)) {
                case Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
                     Character.PRIVATE_USE, Character.SURROGATE, Character.UNASSIGNED -> false;
                default -> true;
            };
            sb.appendCodePoint(shown ? cp : '?');
        }
        return sb.toString();
    }

    /** The trust manager used with ssl.data.verification_mode=certificate. */
    static final class Verifying extends X509ExtendedTrustManager {

        private final Set<String> _pins;

        private final X509ExtendedTrustManager _caTrust;

        private final int _caCount;

        private final String _confName;

        Verifying(Set<String> pins, X509ExtendedTrustManager caTrust, int caCount, String confName) {
            _pins = pins;
            _caTrust = caTrust;
            _caCount = caCount;
            _confName = confName;
        }

        /** FTP client certificates (ssl.client_auth) are checked at login, not here: accepts everything. */
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            check(chain, authType, null, null, null);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            check(chain, authType, socket, null, socket == null ? null : socket.getRemoteSocketAddress());
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            check(chain, authType, null, engine,
                    engine == null || engine.getPeerHost() == null ? null : engine.getPeerHost() + ":" + engine.getPeerPort());
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }

        private void check(X509Certificate[] chain, String authType, Socket socket, SSLEngine engine, Object peer)
                throws CertificateException {
            String where = peer == null ? "unknown address" : peer.toString();
            if (chain == null || chain.length == 0) {
                logger.warn("TLS data connection to {} refused: the other site sent no certificate ({}=certificate "
                        + "in {})", where, VERIFICATION_MODE_KEY, _confName);
                throw new CertificateException("the other site sent no certificate");
            }
            String actual = fingerprint(chain[0]);
            if (_pins.contains(actual)) {
                logger.debug("TLS data connection to {}: certificate {} is pinned", where, actual);
                return;
            }
            String caFailure = null;
            if (_caTrust != null) {
                try {
                    if (socket != null) {
                        _caTrust.checkServerTrusted(chain, authType, socket);
                    } else if (engine != null) {
                        _caTrust.checkServerTrusted(chain, authType, engine);
                    } else {
                        _caTrust.checkServerTrusted(chain, authType);
                    }
                    logger.debug("TLS data connection to {}: certificate {} is signed by a configured CA", where,
                            actual);
                    return;
                } catch (CertificateException e) {
                    caFailure = printable(String.valueOf(e.getMessage()));
                }
            }
            String reason = (_pins.isEmpty() ? "" : "not in " + FINGERPRINT_KEY + ".N")
                    + (_pins.isEmpty() || caFailure == null ? "" : ", and ")
                    + (caFailure == null ? "" : "not accepted by " + CERTIFICATE_AUTHORITIES_KEY + ".N (" + caFailure + ")");
            logger.warn("TLS data connection to {} refused: certificate {} (subject {}) is {}. To accept it, add it "
                    + "to {}.N in {}", where, actual, printable(chain[0].getSubjectX500Principal().getName()), reason,
                    FINGERPRINT_KEY, _confName);
            throw new CertificateException("certificate " + actual + " of the other site is not accepted by "
                    + PREFIX + "* in " + _confName);
        }
    }
}
