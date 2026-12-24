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
package org.drftpd.master.sitebot.config;

import org.drftpd.master.network.BlindTrustManager;
import org.drftpd.master.sitebot.ClientCertificate;
import org.drftpd.master.sitebot.PinnedCertificateTrustManager;
import org.drftpd.master.sitebot.SaslMechanism;
import org.drftpd.master.sitebot.SiteBotSSLSocketFactory;

import javax.net.SocketFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;
import java.nio.file.Path;

/**
 * @author djb61
 * @version $Id$
 */
public class ServerConfig {

    /**
     * How the TLS certificate of an IRC server is checked.
     */
    public enum TlsTrust {
        /** use_ssl=false: no TLS at all */
        PLAIN,
        /** certificate chain validated (JDK trust store, or ssl.strictTrust) and host name verified */
        VERIFIED,
        /** only the certificate whose SHA-256 fingerprint is server.N.ssl.fingerprint is accepted */
        PINNED,
        /** ssl.verify=false (or sasl.allow_insecure_tls=true): the previous blind trust, no host name check */
        UNVERIFIED
    }

    private final int _index;

    private final String _hostName;

    private final int _port;

    private final String _password;

    private final boolean _ssl;

    private final X509TrustManager _trustManager;

    private final String _saslUsername;

    private final String _saslPassword;

    private final boolean _saslRequired;

    private final boolean _saslAllowPlaintext;

    private final boolean _saslAllowInsecureTls;

    /** server.N.ssl.verify, null when not set (verified by default) */
    private final Boolean _verify;

    /** server.N.ssl.fingerprint as configured, null or blank when no certificate is pinned */
    private final String _fingerprint;

    /** server.N.sasl.mechanism as configured, null or blank when not set (PLAIN) */
    private final String _saslMechanism;

    /** server.N.ssl.client_cert as configured, null or blank when not set */
    private final String _clientCert;

    public ServerConfig(String hostName, int port, String password, boolean ssl, X509TrustManager trustManager) {
        this(hostName, port, password, ssl, trustManager, null, null, false, false, false);
    }

    public ServerConfig(String hostName, int port, String password, boolean ssl, X509TrustManager trustManager,
                        String saslUsername, String saslPassword, boolean saslRequired, boolean saslAllowPlaintext,
                        boolean saslAllowInsecureTls) {
        this(0, hostName, port, password, ssl, trustManager, saslUsername, saslPassword, saslRequired,
                saslAllowPlaintext, saslAllowInsecureTls, null, null);
    }

    /**
     * @param index       N of server.N in irc.conf, for log messages (0 if unknown)
     * @param verify      server.N.ssl.verify, null when not set
     * @param fingerprint server.N.ssl.fingerprint, null or blank when not set
     */
    public ServerConfig(int index, String hostName, int port, String password, boolean ssl,
                        X509TrustManager trustManager, String saslUsername, String saslPassword,
                        boolean saslRequired, boolean saslAllowPlaintext, boolean saslAllowInsecureTls,
                        Boolean verify, String fingerprint) {
        this(index, hostName, port, password, ssl, trustManager, saslUsername, saslPassword, saslRequired,
                saslAllowPlaintext, saslAllowInsecureTls, verify, fingerprint, null, null);
    }

    /**
     * @param saslMechanism server.N.sasl.mechanism, null or blank when not set
     * @param clientCert    server.N.ssl.client_cert, null or blank when not set
     */
    public ServerConfig(int index, String hostName, int port, String password, boolean ssl,
                        X509TrustManager trustManager, String saslUsername, String saslPassword,
                        boolean saslRequired, boolean saslAllowPlaintext, boolean saslAllowInsecureTls,
                        Boolean verify, String fingerprint, String saslMechanism, String clientCert) {
        _index = index;
        _hostName = hostName;
        _port = port;
        _password = password;
        _ssl = ssl;
        _trustManager = trustManager;
        _saslUsername = saslUsername;
        _saslPassword = saslPassword;
        _saslRequired = saslRequired;
        _saslAllowPlaintext = saslAllowPlaintext;
        _saslAllowInsecureTls = saslAllowInsecureTls;
        _verify = verify;
        _fingerprint = fingerprint;
        _saslMechanism = saslMechanism;
        _clientCert = clientCert;
    }

    /**
     * Decides how the certificate of a server is checked. Verification is the default and it fails closed:
     * an opt-out only applies when it is explicit and not contradicted.
     * <ul>
     * <li>a pinned fingerprint replaces the chain and host name checks;</li>
     * <li>with SASL the password stays protected as before: verified unless sasl.allow_insecure_tls=true,
     * and even then verified when ssl.verify=true is set explicitly (ssl.verify=false alone does not
     * turn verification off for a SASL server);</li>
     * <li>without SASL: verified unless ssl.verify=false.</li>
     * </ul>
     *
     * @param verify server.N.ssl.verify, null when not set
     */
    public static TlsTrust decideTlsTrust(boolean ssl, Boolean verify, boolean saslEnabled,
                                          boolean saslAllowInsecureTls, boolean pinned) {
        if (!ssl) {
            return TlsTrust.PLAIN;
        }
        if (pinned) {
            return TlsTrust.PINNED;
        }
        if (saslEnabled) {
            if (!saslAllowInsecureTls) {
                return TlsTrust.VERIFIED;
            }
            return Boolean.TRUE.equals(verify) ? TlsTrust.VERIFIED : TlsTrust.UNVERIFIED;
        }
        return verify == null || verify ? TlsTrust.VERIFIED : TlsTrust.UNVERIFIED;
    }

    public TlsTrust getTlsTrust() {
        return decideTlsTrust(_ssl, _verify, isSaslEnabled(), _saslAllowInsecureTls, isPinned());
    }

    /**
     * @return "server.N (host:port)", or "host:port" when N is unknown
     */
    public String describe() {
        String address = _hostName + ":" + _port;
        return _index > 0 ? "server." + _index + " (" + address + ")" : address;
    }

    /**
     * @return N of server.N in irc.conf, 0 if unknown
     */
    public int getIndex() {
        return _index;
    }

    public String getHostName() {
        return _hostName;
    }

    public int getPort() {
        return _port;
    }

    public String getPassword() {
        return _password;
    }

    public SocketFactory getSocketFactory() {
        return getSocketFactory(null);
    }

    /**
     * @param clientKey the client certificate for this server, see {@link #loadClientCert()}, null for none
     */
    public SocketFactory getSocketFactory(X509ExtendedKeyManager clientKey) {
        return switch (getTlsTrust()) {
            case PLAIN -> null;
            // The pin replaces the chain and host name checks: a self-signed certificate is accepted
            // as long as it is exactly this one.
            case PINNED -> new SiteBotSSLSocketFactory(new PinnedCertificateTrustManager(_fingerprint), false, clientKey);
            // The certificate chain must be validated (JDK default trust store instead of the blind trust
            // manager used when ssl.strictTrust=false, or the configured strict trust manager) and the
            // certificate must match the host name.
            case VERIFIED -> new SiteBotSSLSocketFactory(
                    _trustManager instanceof BlindTrustManager ? null : _trustManager, true, clientKey);
            case UNVERIFIED -> new SiteBotSSLSocketFactory(_trustManager, false, clientKey);
        };
    }

    /**
     * @return true when the TLS certificate of this server must be fully verified (validated chain and
     * host name), see {@link #decideTlsTrust}
     */
    public boolean isTlsVerificationRequired() {
        return getTlsTrust() == TlsTrust.VERIFIED;
    }

    /**
     * @return server.N.ssl.verify, null when not set
     */
    public Boolean getVerify() {
        return _verify;
    }

    /**
     * @return true when server.N.ssl.fingerprint is set
     */
    public boolean isPinned() {
        return _fingerprint != null && !_fingerprint.isBlank();
    }

    /**
     * @return server.N.ssl.fingerprint as configured, null when not set
     */
    public String getFingerprint() {
        return isPinned() ? _fingerprint.trim() : null;
    }

    /**
     * @return true when sasl.allow_insecure_tls=true: SASL over TLS without certificate verification
     */
    public boolean isSaslInsecureTlsAllowed() {
        return _saslAllowInsecureTls;
    }

    public boolean isSsl() {
        return _ssl;
    }

    public String getSaslUsername() {
        return _saslUsername;
    }

    public String getSaslPassword() {
        return _saslPassword;
    }

    /**
     * @return true when SASL must succeed, otherwise registration continues without it on failure
     */
    public boolean isSaslRequired() {
        return _saslRequired;
    }

    /**
     * @return true when both a SASL username and password are configured, or a sasl.mechanism is set (or only
     * forgotten). SASL can still be refused, see {@link #getSaslRefusal()}
     */
    public boolean isSaslEnabled() {
        return hasSaslCredentials() || isSet(_saslMechanism) || isSaslMechanismForgotten();
    }

    /**
     * @return true when SASL is required and there is a client certificate, but nothing that says to use it
     */
    private boolean isSaslMechanismForgotten() {
        return _saslRequired && hasClientCert() && !isSet(_saslMechanism) && !hasSaslCredentials();
    }

    private boolean hasSaslCredentials() {
        return _saslUsername != null && !_saslUsername.isEmpty()
                && _saslPassword != null && !_saslPassword.isEmpty();
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * @return the mechanism to use, PLAIN when sasl.mechanism is not set, null when it is not a known one
     */
    public SaslMechanism getSaslMechanism() {
        return isSet(_saslMechanism) ? SaslMechanism.parse(_saslMechanism) : SaslMechanism.PLAIN;
    }

    /**
     * @return true when server.N.ssl.client_cert is set
     */
    public boolean hasClientCert() {
        return isSet(_clientCert);
    }

    /**
     * Reads server.N.ssl.client_cert.
     *
     * @throws org.drftpd.common.network.TlsConfigException if the file cannot be used
     */
    public X509ExtendedKeyManager loadClientCert() {
        return ClientCertificate.load(Path.of(_clientCert.trim()));
    }

    /**
     * @return why SASL is configured but must not be used, null when it can be (or is not configured). Nothing is
     * replaced by another mechanism
     */
    public String getSaslRefusal() {
        if (!isSaslEnabled()) {
            return null;
        }
        if (isSaslMechanismForgotten()) {
            return "ssl.client_cert is set without sasl.mechanism=EXTERNAL";
        }
        SaslMechanism mechanism = getSaslMechanism();
        if (mechanism == null) {
            return "sasl.mechanism=" + _saslMechanism.trim() + " is not valid (use PLAIN, EXTERNAL, SCRAM-SHA-256"
                    + " or SCRAM-SHA-512)";
        }
        if (mechanism == SaslMechanism.EXTERNAL) {
            if (!_ssl) {
                return "sasl.mechanism=EXTERNAL needs use_ssl=true";
            }
            return hasClientCert() ? null : "sasl.mechanism=EXTERNAL needs ssl.client_cert";
        }
        if (!hasSaslCredentials()) {
            return "sasl.mechanism=" + mechanism + " needs sasl.username and sasl.password";
        }
        if (isSaslRefusedWithoutTls()) {
            return "use_ssl=false: refusing to " + (mechanism == SaslMechanism.PLAIN
                    ? "send the SASL password in clear text" : "log in with " + mechanism + " without TLS")
                    + " (set use_ssl=true, or sasl.allow_plaintext=true to override)";
        }
        if (!mechanism.supports(_saslUsername, _saslPassword)) {
            return "sasl.username or sasl.password has characters other than printable ASCII, which "
                    + mechanism + " does not support here";
        }
        return null;
    }

    /**
     * @return true when SASL may be used over a connection without TLS (sasl.allow_plaintext=true)
     */
    public boolean isSaslPlaintextAllowed() {
        return _saslAllowPlaintext;
    }

    /**
     * @return true when SASL is configured but must not be used because the connection is not TLS
     * and using SASL in clear text has not been explicitly allowed
     */
    public boolean isSaslRefusedWithoutTls() {
        return isSaslEnabled() && !_ssl && !_saslAllowPlaintext;
    }
}
