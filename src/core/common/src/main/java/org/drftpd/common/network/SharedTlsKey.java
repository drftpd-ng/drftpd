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

import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.X509KeyManager;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Detects a master/slave connection where both ends use the same TLS key, which happens when the master's
 * drftpd.key was copied to a slave. Anyone holding that slave's files can then pose as the master to slaves
 * that check its certificate, so each slave should have its own key and only the master's certificate.
 */
public final class SharedTlsKey {

    /** What to do about it, appended to the warnings on both sides. */
    public static final String ADVICE = "Run genkey on the slave to give it its own key, copy only the master's "
            + "drftpd.pem to it as config/master.pem (with master.ssl.verification_mode=certificate and "
            + "master.ssl.certificate_authorities.1=config/master.pem), then remove "
            + "the copy of the master's key from the slave. See UPGRADING.txt";

    /** The warning the slave logs, followed by {@link #ADVICE}. */
    public static final String SLAVE_WARNING = "This slave uses the same TLS key as the master (a copy of the "
            + "master's keystore): this defeats certificate checks and pinning: anyone with this slave's files can "
            + "pose as the master to slaves that check its certificate, and to FTP clients that pinned it. ";

    /** Key types looked up in the slave's own key manager. */
    private static final String[] KEY_TYPES = {"EC", "RSA", "RSASSA-PSS", "EdDSA", "DSA"};

    private SharedTlsKey() {
    }

    /**
     * @return true when both certificates are present and hold the same public key, so both ends have the
     * same private key
     */
    public static boolean sameKey(Certificate a, Certificate b) {
        if (a == null || b == null) {
            return false;
        }
        PublicKey ka = a.getPublicKey();
        PublicKey kb = b.getPublicKey();
        if (ka == null || kb == null || ka.getEncoded() == null || kb.getEncoded() == null) {
            return false;
        }
        return Arrays.equals(ka.getEncoded(), kb.getEncoded());
    }

    /**
     * @return true when this end and the remote end of the TLS socket presented the same key. False when
     * either end presented no certificate (for example client authentication is off).
     */
    public static boolean sameKey(SSLSocket socket) {
        Certificate[] local = socket.getSession().getLocalCertificates();
        Certificate[] peer;
        try {
            peer = socket.getSession().getPeerCertificates();
        } catch (SSLPeerUnverifiedException e) {
            return false;
        }
        return local != null && local.length > 0 && peer != null && peer.length > 0 && sameKey(local[0], peer[0]);
    }

    /**
     * @return true when the certificate the peer presented holds the same public key as one of the certificates
     * of {@code ownKeys}. Unlike {@link #sameKey(SSLSocket)} this also works when this end sent no certificate,
     * as a slave does when the master does not ask for one (slavemanager.ssl.client_authentication=none).
     */
    public static boolean peerUsesOneOf(SSLSocket socket, X509KeyManager ownKeys) {
        if (ownKeys == null) {
            return false;
        }
        Certificate[] peer;
        try {
            peer = socket.getSession().getPeerCertificates();
        } catch (SSLPeerUnverifiedException e) {
            return false;
        }
        if (peer == null || peer.length == 0) {
            return false;
        }
        for (String keyType : KEY_TYPES) {
            String[] aliases = ownKeys.getClientAliases(keyType, null);
            if (aliases == null) {
                continue;
            }
            for (String alias : aliases) {
                X509Certificate[] chain = ownKeys.getCertificateChain(alias);
                if (chain != null && chain.length > 0 && sameKey(chain[0], peer[0])) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The slave side check, run once the TLS handshake with the master is done: calls {@code warn} once with
     * {@link #SLAVE_WARNING} and {@link #ADVICE} when the master presented the same key as this slave's
     * certificate, either the one sent in the handshake or one of {@code ownKeys} (the slave's keystore, which
     * also covers a master that did not ask for the slave's certificate). Never throws: a failure is passed to {@code debug} only, since the
     * check must not stop the slave.
     *
     * @param ownKeys supplies the key manager of the slave's keystore (master.ssl.keystore.*); may return null
     */
    public static void checkSlaveSide(SSLSocket socket, Supplier<? extends X509KeyManager> ownKeys,
                                      Consumer<String> warn, BiConsumer<String, Throwable> debug) {
        try {
            if (sameKey(socket) || peerUsesOneOf(socket, ownKeys.get())) {
                warn.accept(SLAVE_WARNING + ADVICE);
            }
        } catch (RuntimeException e) {
            debug.accept("Could not compare the TLS keys of this slave and the master", e);
        }
    }
}
