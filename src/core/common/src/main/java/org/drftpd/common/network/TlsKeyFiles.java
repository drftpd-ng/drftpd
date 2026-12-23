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

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.UnrecoverableKeyException;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * Key and trust managers from the files named in the TLS settings: keystores and PEM files.
 */
final class TlsKeyFiles {

    private TlsKeyFiles() {
    }

    static X509ExtendedKeyManager storeKeyManager(Path path, String type, char[] storePassword, char[] keyPassword,
                                                  String algorithm) {
        try {
            KeyStore store = readStore(path, type, storePassword);
            boolean hasKey = false;
            for (String alias : aliases(store)) {
                hasKey |= store.isKeyEntry(alias);
            }
            if (!hasKey) {
                throw new TlsConfigException("the keystore [" + path + "] does not contain a private key entry");
            }
            return keyManager(store, keyPassword, algorithm);
        } catch (UnrecoverableKeyException e) {
            String message = "failed to load a KeyManager for keystore [" + path.toAbsolutePath()
                    + "], this is usually caused by an incorrect key-password";
            if (keyPassword.length == 0) {
                message += " (no key-password was provided)";
            } else if (Arrays.equals(storePassword, keyPassword)) {
                message += " (we tried to access the key using the same password as the keystore)";
            }
            throw new TlsConfigException(message, e);
        } catch (GeneralSecurityException e) {
            throw new TlsConfigException("failed to load a KeyManager for keystore [" + path + "] of type [" + type
                    + "]", e);
        }
    }

    static X509ExtendedTrustManager storeTrustManager(Path path, String type, char[] password, String algorithm) {
        try {
            KeyStore store = readStore(path, type, password);
            boolean hasCertificate = false;
            for (String alias : aliases(store)) {
                hasCertificate |= store.isCertificateEntry(alias);
            }
            if (!hasCertificate) {
                throw new TlsConfigException("the truststore [" + path
                        + "] does not contain any trusted certificate entries");
            }
            return trustManager(store, algorithm);
        } catch (GeneralSecurityException e) {
            throw new TlsConfigException("cannot create trust manager for path=[" + path.toAbsolutePath()
                    + "] type=[" + type + "] password=[" + (password.length == 0 ? "<empty>" : "<non-empty>") + "]", e);
        }
    }

    /** The trust store of the Java runtime, or the one set with the javax.net.ssl.trustStore* properties. */
    static X509ExtendedTrustManager runtimeTrustManager() {
        try {
            KeyStore store = null;
            if ("PKCS11".equalsIgnoreCase(System.getProperty("javax.net.ssl.trustStoreType"))) {
                store = KeyStore.getInstance("PKCS11");
                store.load(null, System.getProperty("javax.net.ssl.trustStorePassword", "").toCharArray());
            }
            return trustManager(store, TrustManagerFactory.getDefaultAlgorithm());
        } catch (GeneralSecurityException | IOException e) {
            throw new TlsConfigException("failed to initialize a TrustManager for the system keystore", e);
        }
    }

    static X509ExtendedTrustManager pemTrustManager(List<Path> authorities) {
        List<Path> files = authorities.stream().map(Path::toAbsolutePath).toList();
        try {
            KeyStore store = emptyStore();
            for (Path file : files) {
                for (Certificate certificate : readCertificates(file)) {
                    store.setCertificateEntry("cert-" + store.size(), certificate);
                }
            }
            return trustManager(store, TrustManagerFactory.getDefaultAlgorithm());
        } catch (NoSuchFileException e) {
            throw new TlsConfigException("cannot configure trust using PEM certificates " + files
                    + " because one or more files do not exist", e);
        } catch (IOException e) {
            throw new TlsConfigException("cannot configure trust using PEM certificates " + files
                    + " because one or more files cannot be read", e);
        } catch (GeneralSecurityException e) {
            throw new TlsConfigException("cannot create trust using PEM certificates " + files, e);
        }
    }

    static X509ExtendedKeyManager pemKeyManager(Path certificate, Path key, char[] passphrase) {
        PrivateKey privateKey = PemPrivateKey.read(key, passphrase);
        Certificate[] chain;
        try {
            chain = readCertificates(certificate).toArray(new Certificate[0]);
        } catch (NoSuchFileException e) {
            throw new TlsConfigException("the configured ssl certificate file [" + certificate.toAbsolutePath()
                    + "] does not exist", e);
        } catch (IOException e) {
            throw new TlsConfigException("the configured ssl certificate file [" + certificate.toAbsolutePath()
                    + "] cannot be read", e);
        } catch (GeneralSecurityException e) {
            throw new TlsConfigException("cannot load ssl certificate from [" + certificate.toAbsolutePath() + "]", e);
        }
        try {
            KeyStore store = emptyStore();
            store.setKeyEntry("key", privateKey, passphrase, chain);
            return keyManager(store, passphrase, KeyManagerFactory.getDefaultAlgorithm());
        } catch (GeneralSecurityException | IOException e) {
            throw new TlsConfigException("failed to load a KeyManager for certificate/key pair [" + certificate
                    + "], [" + key + "]", e);
        }
    }

    private static Collection<? extends Certificate> readCertificates(Path path)
            throws IOException, GeneralSecurityException {
        try (InputStream in = Files.newInputStream(path)) {
            Collection<? extends Certificate> certificates =
                    CertificateFactory.getInstance("X.509").generateCertificates(in);
            if (certificates.isEmpty()) {
                throw new TlsConfigException("failed to parse any certificates from [" + path.toAbsolutePath() + "]");
            }
            return certificates;
        }
    }

    private static KeyStore readStore(Path path, String type, char[] password) throws GeneralSecurityException {
        KeyStore store = KeyStore.getInstance(type);
        try (InputStream in = Files.newInputStream(path)) {
            store.load(in, password);
            return store;
        } catch (NoSuchFileException e) {
            throw new TlsConfigException("cannot read a [" + type + "] keystore from [" + path.toAbsolutePath()
                    + "] because the file does not exist", e);
        } catch (IOException e) {
            throw new TlsConfigException("cannot read a [" + type + "] keystore from [" + path.toAbsolutePath()
                    + "] - " + e.getMessage(), e);
        }
    }

    private static KeyStore emptyStore() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        return store;
    }

    private static List<String> aliases(KeyStore store) throws GeneralSecurityException {
        List<String> aliases = new ArrayList<>();
        store.aliases().asIterator().forEachRemaining(aliases::add);
        return aliases;
    }

    private static X509ExtendedKeyManager keyManager(KeyStore store, char[] password, String algorithm)
            throws GeneralSecurityException {
        KeyManagerFactory factory = KeyManagerFactory.getInstance(algorithm);
        factory.init(store, password);
        for (KeyManager manager : factory.getKeyManagers()) {
            if (manager instanceof X509ExtendedKeyManager x509) {
                return x509;
            }
        }
        throw new TlsConfigException("failed to find a X509ExtendedKeyManager in the key manager factory for ["
                + algorithm + "]");
    }

    private static X509ExtendedTrustManager trustManager(KeyStore store, String algorithm)
            throws GeneralSecurityException {
        TrustManagerFactory factory = TrustManagerFactory.getInstance(algorithm);
        factory.init(store);
        for (TrustManager manager : factory.getTrustManagers()) {
            if (manager instanceof X509ExtendedTrustManager x509) {
                return x509;
            }
        }
        throw new TlsConfigException("failed to find a X509ExtendedTrustManager in the trust manager factory for ["
                + algorithm + "]");
    }
}
