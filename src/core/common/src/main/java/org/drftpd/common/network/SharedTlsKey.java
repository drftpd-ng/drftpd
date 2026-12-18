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
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.util.Arrays;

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
}
