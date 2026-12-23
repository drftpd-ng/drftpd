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

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;
import java.util.function.Supplier;

/**
 * The TLS settings of one connection type, read from the keys that share a prefix: slavemanager.ssl.* in
 * master.conf and master.ssl.* in slave.conf.
 * <p>
 * The keys, all optional:
 * <ul>
 * <li>supported_protocols.N, cipher_suites.N</li>
 * <li>verification_mode: none, certificate or full (the default)</li>
 * <li>client_authentication: none, optional (the default) or required</li>
 * <li>which certificates are trusted: certificate_authorities.N (PEM files), or truststore.path, .password,
 * .type and .algorithm. Without them, the trust store of the Java runtime</li>
 * <li>the key of this end: certificate, key and key_passphrase (PEM files), or keystore.path, .password,
 * .key_password, .type and .algorithm. Without them, no key</li>
 * </ul>
 * {@link #load} checks the settings but opens no file: that happens in {@link #createKeyManager()} and
 * {@link #createTrustManager()}.
 */
public final class TlsConfiguration {

    static final List<String> DEFAULT_PROTOCOLS = List.of("TLSv1.3", "TLSv1.2", "TLSv1.1");

    static final List<String> DEFAULT_CIPHER_SUITES = List.of(
            "TLS_AES_256_GCM_SHA384",
            "TLS_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA384",
            "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256",
            "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA384",
            "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA",
            "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA",
            "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA",
            "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA",
            "TLS_RSA_WITH_AES_256_GCM_SHA384",
            "TLS_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_RSA_WITH_AES_256_CBC_SHA256",
            "TLS_RSA_WITH_AES_128_CBC_SHA256",
            "TLS_RSA_WITH_AES_256_CBC_SHA",
            "TLS_RSA_WITH_AES_128_CBC_SHA");

    /** Where a key or the trusted certificates come from. The description is logged: it holds no password. */
    private record Source<T>(String description, List<Path> files, Supplier<T> manager) {
        @Override
        public String toString() {
            return description;
        }
    }

    private final List<String> _supportedProtocols;
    private final List<String> _cipherSuites;
    private final TlsVerificationMode _verificationMode;
    private final TlsClientAuthentication _clientAuthentication;
    private final Source<X509ExtendedTrustManager> _trust;
    private final Source<X509ExtendedKeyManager> _key;

    private TlsConfiguration(Settings settings) {
        _supportedProtocols = settings.list("supported_protocols", DEFAULT_PROTOCOLS);
        _cipherSuites = settings.list("cipher_suites", DEFAULT_CIPHER_SUITES);
        String mode = settings.get("verification_mode");
        _verificationMode = mode == null ? TlsVerificationMode.FULL : TlsVerificationMode.parse(mode);
        String clientAuth = settings.get("client_authentication");
        _clientAuthentication = clientAuth == null
                ? TlsClientAuthentication.OPTIONAL : TlsClientAuthentication.parse(clientAuth);
        _trust = trustSource(settings, _verificationMode);
        _key = keySource(settings);
    }

    /**
     * @param prefix     prefix of the keys, ending with a dot, e.g. "slavemanager.ssl."
     * @param properties the content of master.conf or slave.conf
     * @throws TlsConfigException if a setting is not valid, or two settings exclude each other
     */
    public static TlsConfiguration load(String prefix, Properties properties) {
        return new TlsConfiguration(new Settings(prefix, properties));
    }

    public List<String> getSupportedProtocols() {
        return _supportedProtocols;
    }

    public List<String> getCipherSuites() {
        return _cipherSuites;
    }

    public TlsVerificationMode getVerificationMode() {
        return _verificationMode;
    }

    public TlsClientAuthentication getClientAuthentication() {
        return _clientAuthentication;
    }

    /**
     * @return true when certificates are checked against certificate_authorities or truststore.path, false when
     * they are checked against the trust store of the Java runtime or not at all
     */
    public boolean hasConfiguredTrust() {
        return !_trust.files().isEmpty();
    }

    /**
     * Reads the key of this end from its files.
     *
     * @return the key manager, or null when no key is configured
     * @throws TlsConfigException if a file is missing, cannot be read or holds no usable key
     */
    public X509ExtendedKeyManager createKeyManager() {
        return _key.manager().get();
    }

    /**
     * Reads the trusted certificates from their files.
     *
     * @throws TlsConfigException if a file is missing, cannot be read or holds no certificate
     */
    public X509ExtendedTrustManager createTrustManager() {
        return _trust.manager().get();
    }

    /** For the log: which files are used, never a password. */
    @Override
    public String toString() {
        return "TlsConfiguration{trust=" + _trust + ", key=" + _key + ", verificationMode=" + _verificationMode
                + ", clientAuthentication=" + _clientAuthentication + ", cipherSuites=" + _cipherSuites
                + ", supportedProtocols=" + _supportedProtocols + '}';
    }

    private static Source<X509ExtendedTrustManager> trustSource(Settings settings, TlsVerificationMode mode) {
        List<Path> authorities = settings.list("certificate_authorities", List.of()).stream().map(Path::of).toList();
        Path store = settings.path("truststore.path");
        if (!authorities.isEmpty() && store != null) {
            throw settings.exclusive("certificate_authorities", "truststore.path");
        }
        if (!mode.isCertificateVerificationEnabled()) {
            return new Source<>("trust everything", List.of(), TrustEverything::new);
        }
        if (!authorities.isEmpty()) {
            return new Source<>("PEM" + authorities.stream().map(Path::toAbsolutePath).toList(), authorities,
                    () -> TlsKeyFiles.pemTrustManager(authorities));
        }
        if (store != null) {
            char[] password = settings.password("truststore.password");
            String type = settings.get("truststore.type", storeType(store));
            String algorithm = settings.get("truststore.algorithm", TrustManagerFactory.getDefaultAlgorithm());
            return new Source<>("truststore[" + store.toAbsolutePath() + "]", List.of(store),
                    () -> TlsKeyFiles.storeTrustManager(store, type, password, algorithm));
        }
        return new Source<>("Java runtime trust store", List.of(), TlsKeyFiles::runtimeTrustManager);
    }

    private static Source<X509ExtendedKeyManager> keySource(Settings settings) {
        Path certificate = settings.path("certificate");
        Path key = settings.path("key");
        Path store = settings.path("keystore.path");
        if (certificate != null && store != null) {
            throw settings.exclusive("certificate", "keystore.path");
        }
        if (certificate != null || key != null) {
            if (key == null) {
                throw settings.incomplete("certificate", "key");
            }
            if (certificate == null) {
                throw settings.incomplete("key", "certificate");
            }
            char[] passphrase = settings.password("key_passphrase");
            return new Source<>("PEM[certificate=" + certificate.toAbsolutePath() + ", key=" + key.toAbsolutePath()
                    + "]", List.of(certificate, key), () -> TlsKeyFiles.pemKeyManager(certificate, key, passphrase));
        }
        if (store != null) {
            char[] password = settings.password("keystore.password");
            char[] ownPassword = settings.password("keystore.key_password");
            char[] keyPassword = ownPassword.length == 0 ? password : ownPassword;
            String type = settings.get("keystore.type", storeType(store));
            String algorithm = settings.get("keystore.algorithm", KeyManagerFactory.getDefaultAlgorithm());
            return new Source<>("keystore[" + store.toAbsolutePath() + "]", List.of(store),
                    () -> TlsKeyFiles.storeKeyManager(store, type, password, keyPassword, algorithm));
        }
        return new Source<>("none", List.of(), () -> null);
    }

    /**
     * The store type to use when none is set. "jks" also opens PKCS12 files, which is what genkey writes to
     * drftpd.key: the Java runtime detects the format (keystore.type.compat, on by default).
     */
    private static String storeType(Path path) {
        String name = path.toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".p12") || name.endsWith(".pfx") || name.endsWith(".pkcs12") ? "PKCS12" : "jks";
    }

    /** The keys below one prefix. An empty value counts as not set. */
    private record Settings(String prefix, Properties properties) {

        private Settings {
            Objects.requireNonNull(properties, "properties cannot be null");
            if (!prefix.endsWith(".")) {
                throw new IllegalArgumentException("Setting prefix [" + prefix + "] must end in '.'");
            }
        }

        String get(String key) {
            String value = properties.getProperty(prefix + key);
            return value == null || value.isEmpty() ? null : value;
        }

        String get(String key, String defaultValue) {
            String value = get(key);
            return value == null ? defaultValue : value;
        }

        Path path(String key) {
            String value = get(key);
            return value == null ? null : Path.of(value);
        }

        char[] password(String key) {
            return get(key, "").toCharArray();
        }

        /** key.1, key.2, ... up to the first number that is missing. */
        List<String> list(String key, List<String> defaultValue) {
            List<String> values = new ArrayList<>();
            String value;
            while ((value = properties.getProperty(prefix + key + "." + (values.size() + 1))) != null) {
                values.add(value);
            }
            return values.isEmpty() ? defaultValue : List.copyOf(values);
        }

        TlsConfigException exclusive(String key, String other) {
            return new TlsConfigException("cannot specify both [" + prefix + key + "] and [" + prefix + other + "]");
        }

        TlsConfigException incomplete(String key, String missing) {
            return new TlsConfigException("cannot specify [" + prefix + key + "] without also setting [" + prefix
                    + missing + "]");
        }
    }

    /** verification_mode=none: any certificate is accepted. */
    private static final class TrustEverything extends X509ExtendedTrustManager {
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
