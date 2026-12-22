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
package org.drftpd.master.commands.login;

import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.master.slavemanagement.SlaveCertificatePin;
import org.drftpd.master.usermanager.User;

import javax.net.ssl.SSLSocket;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * TLS client certificates of FTP users (issue #136, docs/rfc/0003-ftp-client-certificate-auth.md).
 * <p>
 * The master asks for a certificate during AUTH TLS when {@code ssl.client_auth} in master.conf is
 * {@code want} or {@code need}. Any certificate passes the handshake, which only proves that the client
 * holds its private key. Who it belongs to is decided at login, by comparing its SHA-256 fingerprint with
 * the ones stored on the account named in USER. Names in the certificate are never looked at: anybody can
 * put any name in a self-signed certificate.
 */
public final class ClientCertificate {

    /** master.conf key */
    public static final String CLIENT_AUTH_KEY = "ssl.client_auth";

    /** perms.conf: these users can only log in with a certificate that is on their account */
    public static final String PERM_REQUIRED = "usercertrequired";

    /** perms.conf: a certificate that is on their account logs these users in without a password */
    public static final String PERM_LOGIN = "usercertlogin";

    /** Most fingerprints one account can hold */
    static final int MAX_PER_USER = 20;

    private static final String ENTRY_SEPARATOR = " ";

    private static final String DATE_SEPARATOR = "|";

    private ClientCertificate() {
    }

    /** Whether FTP clients are asked for a certificate during AUTH TLS. */
    public enum Mode {
        /** Not asked (default) */
        NONE,
        /** Asked, a client without one continues */
        WANT,
        /** Asked, the handshake fails without one */
        NEED;

        /**
         * @throws IllegalArgumentException when ssl.client_auth is not none, want or need
         */
        public static Mode fromConfig(Properties cfg) {
            String value = cfg.getProperty(CLIENT_AUTH_KEY, "none").trim();
            return switch (value.toLowerCase(Locale.ROOT)) {
                case "none", "" -> NONE;
                case "want" -> WANT;
                case "need" -> NEED;
                default -> throw new IllegalArgumentException(CLIENT_AUTH_KEY + " in master.conf is '" + value
                        + "', expected none, want or need");
            };
        }

        /** Applies this mode to a socket already in server mode (setUseClientMode resets it). */
        public void apply(SSLSocket socket) {
            switch (this) {
                case WANT -> socket.setWantClientAuth(true);
                case NEED -> socket.setNeedClientAuth(true);
                case NONE -> {
                    // the JDK default
                }
            }
        }
    }

    /** What USER does with the certificate of the connection. */
    public enum Decision {
        /** Go on with the password */
        PASSWORD,
        /** The certificate is enough */
        LOGIN,
        /** Refused: a certificate is required and the client presented none */
        MISSING,
        /** Refused: a certificate is required and the presented one is not on the account */
        MISMATCH
    }

    /**
     * @param required  the user matches usercertrequired
     * @param certLogin the user matches usercertlogin
     * @param presented fingerprint presented on this connection, or null
     * @param onAccount whether that fingerprint is on the account
     */
    static Decision decide(boolean required, boolean certLogin, String presented, boolean onAccount) {
        if (presented != null && onAccount) {
            return certLogin ? Decision.LOGIN : Decision.PASSWORD;
        }
        if (required) {
            return presented == null ? Decision.MISSING : Decision.MISMATCH;
        }
        return Decision.PASSWORD;
    }

    /**
     * @return the fingerprint of the certificate the client presented, or null if it presented none
     */
    public static String presentedFingerprint(SSLSocket socket) throws CertificateEncodingException {
        X509Certificate cert = SlaveCertificatePin.peerCertificate(socket);
        return cert == null ? null : SlaveCertificatePin.fingerprint(cert);
    }

    /**
     * @return the fingerprints on the account with the date each was added, in the order they were added
     */
    public static Map<String, String> list(User user) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String entry : user.getKeyedMap().getObject(UserManagement.CERT_FINGERPRINTS, "").split(ENTRY_SEPARATOR)) {
            int pos = entry.indexOf(DATE_SEPARATOR);
            String fingerprint = SlaveCertificatePin.canonical(pos == -1 ? entry : entry.substring(0, pos));
            if (fingerprint != null) {
                result.put(fingerprint, pos == -1 ? "" : entry.substring(pos + 1));
            }
        }
        return result;
    }

    /** @return true if the fingerprint is on the account; false for null */
    public static boolean isOnAccount(User user, String fingerprint) {
        return fingerprint != null && list(user).containsKey(fingerprint);
    }

    /**
     * Adds a fingerprint to the account. The caller commits the user.
     *
     * @param fingerprint in the canonical form of {@link SlaveCertificatePin#canonical}
     * @return false if it was already there
     * @throws IllegalStateException when the account holds {@link #MAX_PER_USER} fingerprints
     */
    public static boolean add(User user, String fingerprint) {
        synchronized (user) {
            Map<String, String> all = list(user);
            if (all.containsKey(fingerprint)) {
                return false;
            }
            if (all.size() >= MAX_PER_USER) {
                throw new IllegalStateException("An account can hold at most " + MAX_PER_USER + " certificates");
            }
            all.put(fingerprint, LocalDate.now(ZoneId.systemDefault()).toString());
            store(user, all);
            return true;
        }
    }

    /**
     * Removes a fingerprint from the account. The caller commits the user.
     *
     * @return false if it was not there
     */
    public static boolean remove(User user, String fingerprint) {
        synchronized (user) {
            Map<String, String> all = list(user);
            if (!all.containsKey(fingerprint)) {
                return false;
            }
            all.remove(fingerprint);
            store(user, all);
            return true;
        }
    }

    // A plain string and not a list, so the user files need no new type
    private static void store(User user, Map<String, String> all) {
        if (all.isEmpty()) {
            user.getKeyedMap().remove(UserManagement.CERT_FINGERPRINTS);
            return;
        }
        StringBuilder sb = new StringBuilder();
        all.forEach((fingerprint, date) -> sb.append(sb.isEmpty() ? "" : ENTRY_SEPARATOR)
                .append(fingerprint).append(DATE_SEPARATOR).append(date));
        user.getKeyedMap().setObject(UserManagement.CERT_FINGERPRINTS, sb.toString());
    }
}
