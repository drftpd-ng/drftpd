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

import org.drftpd.common.network.PemPrivateKey;
import org.drftpd.common.network.TlsConfigException;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;

/**
 * The TLS client certificate of server.N.ssl.client_cert: one PEM file with the private key and the certificate, as
 * written by "openssl req -x509 -nodes -keyout file -out file".
 */
public final class ClientCertificate {

    private static final String BEGIN = "-----BEGIN CERTIFICATE-----";
    private static final String END = "-----END CERTIFICATE-----";

    private ClientCertificate() {
    }

    /**
     * @return a key manager that presents this certificate
     * @throws TlsConfigException if the file cannot be used. The message says why, without any content of the file
     */
    public static X509ExtendedKeyManager load(Path path) {
        String file = path.toAbsolutePath().toString();
        List<String> lines;
        try {
            // PEM is ASCII, but OpenSSL can write names in any charset around the blocks
            lines = Files.readAllLines(path, StandardCharsets.ISO_8859_1).stream().map(String::trim).toList();
        } catch (NoSuchFileException e) {
            throw new TlsConfigException("[" + file + "] does not exist", e);
        } catch (IOException e) {
            throw new TlsConfigException("[" + file + "] cannot be read", e);
        }
        if (lines.contains("-----BEGIN ENCRYPTED PRIVATE KEY-----") || lines.contains("Proc-Type: 4,ENCRYPTED")) {
            throw new TlsConfigException("the private key in [" + file
                    + "] is encrypted, write it without a passphrase (openssl option -nodes)");
        }

        // the first certificate is the one of the bot, others are its CA chain
        StringBuilder certificates = new StringBuilder();
        List<String> others = new ArrayList<>();
        boolean inCertificate = false;
        for (String line : lines) {
            inCertificate |= line.equals(BEGIN);
            if (inCertificate) {
                certificates.append(line).append('\n');
            } else {
                others.add(line);
            }
            inCertificate &= !line.equals(END);
        }
        if (certificates.isEmpty()) {
            throw new TlsConfigException("[" + file + "] contains no certificate");
        }
        if (others.stream().noneMatch(line -> line.endsWith("PRIVATE KEY-----"))) {
            throw new TlsConfigException("[" + file + "] contains no private key");
        }

        PrivateKey key = PemPrivateKey.parse(others, file, new char[0]);
        try {
            X509Certificate[] chain = CertificateFactory.getInstance("X.509")
                    .generateCertificates(new ByteArrayInputStream(certificates.toString().getBytes(StandardCharsets.ISO_8859_1)))
                    .toArray(new X509Certificate[0]);
            chain[0].checkValidity();
            if (!matches(key, chain[0].getPublicKey())) {
                throw new TlsConfigException("the private key in [" + file + "] does not belong to the "
                        + (chain.length > 1 ? "first " : "") + "certificate in it");
            }
            return keyManager(key, chain);
        } catch (CertificateExpiredException e) {
            throw new TlsConfigException("the certificate in [" + file + "] has expired", e);
        } catch (CertificateNotYetValidException e) {
            throw new TlsConfigException("the certificate in [" + file + "] is not valid yet", e);
        } catch (GeneralSecurityException | IOException e) {
            throw new TlsConfigException("the certificate in [" + file + "] cannot be used", e);
        }
    }

    /** Signs a few bytes with the key and checks them with the certificate. */
    private static boolean matches(PrivateKey key, PublicKey publicKey) throws GeneralSecurityException {
        Signature signature = Signature.getInstance(switch (key.getAlgorithm()) {
            case "RSA" -> "SHA256withRSA";
            case "EC" -> "SHA256withECDSA";
            case "EdDSA", "Ed25519", "Ed448" -> "EdDSA";
            default -> throw new TlsConfigException("keys of type " + key.getAlgorithm()
                    + " are not supported for a client certificate, use RSA, EC or Ed25519");
        });
        byte[] data = "client certificate".getBytes(StandardCharsets.US_ASCII);
        signature.initSign(key);
        signature.update(data);
        byte[] signed = signature.sign();
        try {
            signature.initVerify(publicKey);
            signature.update(data);
            return signature.verify(signed);
        } catch (InvalidKeyException | SignatureException e) {
            // a key of another type or size
            return false;
        }
    }

    private static X509ExtendedKeyManager keyManager(PrivateKey key, X509Certificate[] chain)
            throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        // the password only protects the store in memory
        char[] password = "memory".toCharArray();
        store.setKeyEntry("client", key, password, chain);
        KeyManagerFactory factory = KeyManagerFactory.getInstance("SunX509");
        factory.init(store, password);
        for (KeyManager manager : factory.getKeyManagers()) {
            if (manager instanceof X509ExtendedKeyManager x509) {
                return new AnyIssuer(x509);
            }
        }
        throw new GeneralSecurityException("no X.509 key manager");
    }

    /**
     * Presents the certificate whatever CAs the server lists in its request, as other IRC clients do. The default
     * key manager would silently leave out a self-signed certificate when the server lists any.
     */
    private static final class AnyIssuer extends X509ExtendedKeyManager {
        private final X509ExtendedKeyManager _delegate;

        AnyIssuer(X509ExtendedKeyManager delegate) {
            _delegate = delegate;
        }

        @Override
        public String[] getClientAliases(String keyType, Principal[] issuers) {
            return _delegate.getClientAliases(keyType, null);
        }

        @Override
        public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
            return _delegate.chooseClientAlias(keyType, null, socket);
        }

        @Override
        public String[] getServerAliases(String keyType, Principal[] issuers) {
            return null;
        }

        @Override
        public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
            return null;
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias) {
            return _delegate.getCertificateChain(alias);
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            return _delegate.getPrivateKey(alias);
        }
    }
}
