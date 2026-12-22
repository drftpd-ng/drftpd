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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Properties;

import static org.drftpd.common.network.TlsTestKeys.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The slavemanager.ssl.* and master.ssl.* keys: defaults, values, errors and the key files they name.
 */
public class TlsConfigurationTest {

    private static TlsConfiguration load(String... keyValues) {
        Properties p = new Properties();
        for (int i = 0; i < keyValues.length; i += 2) {
            p.setProperty("test.ssl." + keyValues[i], keyValues[i + 1]);
        }
        return TlsConfiguration.load("test.ssl.", p);
    }

    private static String error(org.junit.jupiter.api.function.Executable executable) {
        return assertThrows(TlsConfigException.class, executable).getMessage();
    }

    private static Path pem(String name) {
        try {
            return Path.of(TlsConfigurationTest.class.getResource("pem/" + name).toURI());
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Loads the pair and checks that the key belongs to the certificate, by signing with it. */
    private static void assertPemKey(String key, String certificate, String passphrase, String keyType,
                                     String signatureAlgorithm) throws Exception {
        X509ExtendedKeyManager manager = load("key", pem(key).toString(), "certificate", pem(certificate).toString(),
                "key_passphrase", passphrase).createKeyManager();
        String[] aliases = manager.getServerAliases(keyType, null);
        assertNotNull(aliases, key);
        PrivateKey privateKey = manager.getPrivateKey(aliases[0]);
        Signature signature = Signature.getInstance(signatureAlgorithm);
        signature.initSign(privateKey);
        signature.update(new byte[]{1, 2, 3});
        byte[] signed = signature.sign();
        signature.initVerify(manager.getCertificateChain(aliases[0])[0]);
        signature.update(new byte[]{1, 2, 3});
        assertTrue(signature.verify(signed), key);
    }

    @Test
    public void defaults() {
        TlsConfiguration c = load();
        assertEquals(List.of("TLSv1.3", "TLSv1.2", "TLSv1.1"), c.getSupportedProtocols());
        assertEquals(TlsConfiguration.DEFAULT_CIPHER_SUITES, c.getCipherSuites());
        assertEquals(TlsVerificationMode.FULL, c.getVerificationMode());
        assertEquals(TlsClientAuthentication.OPTIONAL, c.getClientAuthentication());
        assertFalse(c.hasConfiguredTrust());
        assertNull(c.createKeyManager());
        // the certificate authorities of the Java runtime
        assertTrue(c.createTrustManager().getAcceptedIssuers().length > 0);
    }

    @Test
    public void emptyValuesAreNotSet() {
        TlsConfiguration c = load("verification_mode", "", "client_authentication", "", "keystore.path", "",
                "truststore.path", "", "certificate", "", "key", "");
        assertEquals(TlsVerificationMode.FULL, c.getVerificationMode());
        assertEquals(TlsClientAuthentication.OPTIONAL, c.getClientAuthentication());
        assertFalse(c.hasConfiguredTrust());
        assertNull(c.createKeyManager());
    }

    @Test
    public void values() {
        TlsConfiguration c = load("supported_protocols.1", "TLSv1.3", "supported_protocols.2", "TLSv1.2",
                // .4 is not read: .3 is missing
                "supported_protocols.4", "TLSv1.1", "cipher_suites.1", "TLS_AES_128_GCM_SHA256",
                "verification_mode", "Certificate", "client_authentication", "REQUIRED");
        assertEquals(List.of("TLSv1.3", "TLSv1.2"), c.getSupportedProtocols());
        assertEquals(List.of("TLS_AES_128_GCM_SHA256"), c.getCipherSuites());
        assertEquals(TlsVerificationMode.CERTIFICATE, c.getVerificationMode());
        assertEquals(TlsClientAuthentication.REQUIRED, c.getClientAuthentication());
    }

    @Test
    public void badValues() {
        assertEquals("could not resolve ssl client verification mode, unknown value [strict], recognised values are "
                + "[none,certificate,full]", error(() -> load("verification_mode", "strict")));
        assertEquals("could not resolve ssl client authentication, unknown value [want], recognised values are "
                + "[none,optional,required]", error(() -> load("client_authentication", "want")));
    }

    @Test
    public void settingsThatExcludeOrNeedEachOther() {
        assertEquals("cannot specify both [test.ssl.certificate_authorities] and [test.ssl.truststore.path]",
                error(() -> load("certificate_authorities.1", "ca.pem", "truststore.path", "trust.p12",
                        "verification_mode", "none")));
        assertEquals("cannot specify both [test.ssl.certificate] and [test.ssl.keystore.path]",
                error(() -> load("certificate", "c.pem", "key", "k.pem", "keystore.path", "k.p12")));
        assertEquals("cannot specify [test.ssl.certificate] without also setting [test.ssl.key]",
                error(() -> load("certificate", "c.pem")));
        assertEquals("cannot specify [test.ssl.key] without also setting [test.ssl.certificate]",
                error(() -> load("key", "k.pem")));
    }

    @Test
    public void keystore() {
        X509ExtendedKeyManager manager = load(TlsTestKeys.keystore(SLAVE)).createKeyManager();
        assertEquals(1, manager.getServerAliases("EC", null).length);
    }

    /** genkey writes a PKCS12 store to drftpd.key, a name that says nothing about the type. */
    @Test
    public void keystoreTypeIsDetected(@TempDir Path dir) throws Exception {
        Path key = Files.copy(SLAVE, dir.resolve("drftpd.key"));
        assertNotNull(load(TlsTestKeys.keystore(key)).createKeyManager().getServerAliases("EC", null));
    }

    @Test
    public void keystoreErrors(@TempDir Path dir) throws Exception {
        Path missing = dir.resolve("missing.p12");
        assertEquals("cannot read a [PKCS12] keystore from [" + missing + "] because the file does not exist",
                error(() -> load(TlsTestKeys.keystore(missing)).createKeyManager()));
        String wrong = error(() -> load("keystore.path", SLAVE.toString(), "keystore.password", "wrong")
                .createKeyManager());
        assertTrue(wrong.startsWith("cannot read a [PKCS12] keystore from [" + SLAVE + "] - "), wrong);
        assertEquals("the keystore [" + SLAVE_TRUSTSTORE + "] does not contain a private key entry",
                error(() -> load(TlsTestKeys.keystore(SLAVE_TRUSTSTORE)).createKeyManager()));
        String keyPassword = error(() -> load(TlsTestKeys.keystore(SLAVE, "keystore.key_password", "wrong"))
                .createKeyManager());
        assertEquals("failed to load a KeyManager for keystore [" + SLAVE
                + "], this is usually caused by an incorrect key-password", keyPassword);
    }

    @Test
    public void pemKeys() throws Exception {
        for (String key : List.of("ec.pem", "ec-with-parameters.pem", "ec-aes256.pem", "ec-pkcs8.pem",
                "ec-pkcs8-aes256.pem")) {
            assertPemKey(key, "ec-cert.pem", PASSWORD, "EC", "SHA384withECDSA");
        }
        for (String key : List.of("rsa.pem", "rsa-des.pem", "rsa-des3.pem", "rsa-aes128.pem", "rsa-aes192.pem")) {
            assertPemKey(key, "rsa-cert.pem", PASSWORD, "RSA", "SHA256withRSA");
        }
        assertPemKey("dsa.pem", "dsa-cert.pem", "", "DSA", "SHA256withDSA");
        assertPemKey("ed25519-pkcs8.pem", "ed25519-cert.pem", "", "EdDSA", "Ed25519");
    }

    @Test
    public void pemKeyErrors(@TempDir Path dir) throws Exception {
        String cert = pem("ec-cert.pem").toString();
        Path missing = dir.resolve("missing.pem");
        assertEquals("private key file [" + missing + "] does not exist",
                error(() -> load("key", missing.toString(), "certificate", cert).createKeyManager()));
        assertEquals("the configured ssl certificate file [" + missing + "] does not exist",
                error(() -> load("key", pem("ec.pem").toString(), "certificate", missing.toString())
                        .createKeyManager()));
        for (String key : List.of("ec-aes256.pem", "ec-pkcs8-aes256.pem")) {
            for (String passphrase : List.of("", "wrong")) {
                assertEquals("private key file [" + pem(key) + "] cannot be parsed",
                        error(() -> load("key", pem(key).toString(), "certificate", cert, "key_passphrase", passphrase)
                                .createKeyManager()));
            }
        }
        assertEquals("error parsing Private Key [" + pem("ec-cert.pem")
                        + "], file does not contain a supported key format",
                error(() -> load("key", cert, "certificate", cert).createKeyManager()));
        List<String> lines = Files.readAllLines(pem("ec.pem"));
        Path broken = dir.resolve("broken.pem");
        for (List<String> content : List.of(lines.subList(0, 3), // no footer
                List.of(lines.get(0), lines.get(1), lines.get(lines.size() - 1)), // cut short
                List.of(lines.get(0), "?", lines.get(lines.size() - 1)))) {
            Files.write(broken, content);
            assertEquals("private key file [" + broken + "] cannot be parsed",
                    error(() -> load("key", broken.toString(), "certificate", cert).createKeyManager()));
        }
        Files.write(broken, List.of("no key here"));
        assertEquals("Error parsing Private Key [" + broken + "], file is empty",
                error(() -> load("key", broken.toString(), "certificate", cert).createKeyManager()));
    }

    @Test
    public void trustedCertificates() throws Exception {
        X509Certificate[] slave = load(TlsTestKeys.keystore(SLAVE)).createKeyManager().getCertificateChain("drftpd");
        X509Certificate[] master = load(TlsTestKeys.keystore(MASTER_NAMED)).createKeyManager()
                .getCertificateChain("drftpd");
        for (TlsConfiguration c : List.of(
                load("verification_mode", "certificate", "certificate_authorities.1", SLAVE_PEM.toString()),
                load("verification_mode", "certificate", "truststore.path", SLAVE_TRUSTSTORE.toString(),
                        "truststore.password", PASSWORD))) {
            assertTrue(c.hasConfiguredTrust());
            X509ExtendedTrustManager trust = c.createTrustManager();
            trust.checkClientTrusted(slave, "EC", (Socket) null);
            assertThrows(CertificateException.class, () -> trust.checkClientTrusted(master, "EC", (Socket) null));
        }
        X509ExtendedTrustManager both = load("certificate_authorities.1", SLAVE_PEM.toString(),
                "certificate_authorities.2", MASTER_NAMED_PEM.toString()).createTrustManager();
        assertEquals(2, both.getAcceptedIssuers().length);
        TlsConfiguration none = load("verification_mode", "none", "certificate_authorities.1", SLAVE_PEM.toString());
        assertFalse(none.hasConfiguredTrust());
        none.createTrustManager().checkClientTrusted(master, "EC", (Socket) null);
    }

    @Test
    public void trustErrors(@TempDir Path dir) throws Exception {
        Path missing = dir.resolve("missing.pem");
        assertEquals("cannot configure trust using PEM certificates [" + missing
                + "] because one or more files do not exist",
                error(() -> load("certificate_authorities.1", missing.toString()).createTrustManager()));
        Path empty = Files.createFile(dir.resolve("empty.pem"));
        assertEquals("failed to parse any certificates from [" + empty + "]",
                error(() -> load("certificate_authorities.1", empty.toString()).createTrustManager()));
        assertEquals("the truststore [" + SLAVE + "] does not contain any trusted certificate entries",
                error(() -> load("truststore.path", SLAVE.toString(), "truststore.password", PASSWORD)
                        .createTrustManager()));
    }

    /** The configuration is logged when a slave starts. */
    @Test
    public void descriptionHoldsNoPassword() {
        String text = load(TlsTestKeys.keystore(SLAVE, "keystore.key_password", "other-secret",
                "truststore.path", SLAVE_TRUSTSTORE.toString(), "truststore.password", PASSWORD)).toString();
        assertTrue(text.contains(SLAVE.toString()), text);
        assertTrue(text.contains(SLAVE_TRUSTSTORE.toString()), text);
        assertFalse(text.contains(PASSWORD), text);
        assertFalse(text.contains("other-secret"), text);
    }
}
