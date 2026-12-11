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

import org.drftpd.master.slavemanagement.SlaveCertificatePin;

import javax.net.ssl.X509TrustManager;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;

/**
 * Accepts exactly one server certificate, identified by its SHA-256 fingerprint (server.N.ssl.fingerprint),
 * whoever signed it: for private ircds with a self-signed certificate. The chain and the host name are not
 * checked, the pin replaces them. A fingerprint that cannot be read accepts nothing.
 */
public class PinnedCertificateTrustManager implements X509TrustManager {

    private final String _configured;

    /** canonical SHA256:HEX form, null when the configured value is not a SHA-256 fingerprint */
    private final String _pin;

    public PinnedCertificateTrustManager(String configured) {
        _configured = configured;
        _pin = configured == null ? null : SlaveCertificatePin.canonical(configured);
    }

    /**
     * @return the fingerprint in the form server.N.ssl.fingerprint expects, or null if it is not
     * 32 bytes of hex (with an optional SHA256: prefix, colons or spaces between bytes)
     */
    public static String canonical(String configured) {
        return configured == null ? null : SlaveCertificatePin.canonical(configured);
    }

    /**
     * @return the SHA-256 fingerprint of the certificate as {@code SHA256:<uppercase hex>}
     */
    public static String fingerprint(X509Certificate cert) throws CertificateEncodingException {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
            return "SHA256:" + HexFormat.of().withUpperCase().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            // Every Java platform is required to support SHA-256
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        throw new CertificateException("Client certificates are not accepted");
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        if (_pin == null) {
            throw new CertificateException("ssl.fingerprint [" + _configured
                    + "] is not a SHA-256 fingerprint, refusing every certificate");
        }
        if (chain == null || chain.length == 0) {
            throw new CertificateException("The server sent no certificate");
        }
        String actual = fingerprint(chain[0]);
        if (!_pin.equals(actual)) {
            throw new CertificateException("certificate fingerprint " + actual
                    + " does not match the pinned ssl.fingerprint " + _pin);
        }
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
    }
}
