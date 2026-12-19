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
package org.drftpd.master.slavemanagement;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.network.SharedTlsKey;

import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Warnings about slave TLS certificates that the master does not check.
 * <p>
 * With {@code slavemanager.ssl.verification_mode=none} (the default) the master accepts any client
 * certificate from a slave. Only slaves with a pinned fingerprint ({@code SITE SLAVE <name> SET fingerprint})
 * have their certificate checked. This class logs a warning at startup, and one warning per slave that
 * connects without a pinned fingerprint, once per slave for the lifetime of the master.
 */
public class SlaveCertificateWarning {

    private static final Logger logger = LogManager.getLogger(SlaveCertificateWarning.class);

    private final boolean _verificationDisabled;

    private final Set<String> _warned = ConcurrentHashMap.newKeySet();

    private final Set<String> _warnedSameKey = ConcurrentHashMap.newKeySet();

    /**
     * @param verificationDisabled true when slavemanager.ssl.verification_mode does not check certificates
     */
    public SlaveCertificateWarning(boolean verificationDisabled) {
        _verificationDisabled = verificationDisabled;
    }

    private static boolean isPinned(String pinned) {
        return pinned != null && !pinned.isBlank();
    }

    /**
     * @return the names of the given slaves that have no pinned fingerprint
     */
    static List<String> unpinnedSlaves(Collection<RemoteSlave> slaves) {
        return slaves.stream()
                .filter(s -> !isPinned(s.getProperty(SlaveCertificatePin.PROPERTY)))
                .map(RemoteSlave::getName)
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .collect(Collectors.toList());
    }

    /**
     * Startup decision: warn when certificates are not verified, unless every known slave is pinned.
     *
     * @param slaveCount number of known slaves
     * @param unpinned   names of the known slaves without a pinned fingerprint
     */
    boolean shouldWarnAtStartup(int slaveCount, List<String> unpinned) {
        return _verificationDisabled && (slaveCount == 0 || !unpinned.isEmpty());
    }

    /**
     * Logs the startup warning, if needed.
     */
    public void logStartup(Collection<RemoteSlave> slaves) {
        if (!_verificationDisabled) {
            return;
        }
        List<String> unpinned = unpinnedSlaves(slaves);
        if (shouldWarnAtStartup(slaves.size(), unpinned)) {
            logger.warn("slavemanager.ssl.verification_mode is none: the master does not check the TLS certificate "
                    + "of slaves without a pinned fingerprint{}. When such a slave connects the master logs the "
                    + "command to pin its certificate: SITE SLAVE <slavename> SET fingerprint SHA256:<fingerprint>",
                    unpinned.isEmpty() ? "" : " (" + String.join(", ", unpinned) + ")");
        } else {
            logger.info("slavemanager.ssl.verification_mode is none, all {} slaves have a pinned certificate "
                    + "fingerprint", slaves.size());
        }
    }

    /**
     * Per slave decision: warn when certificates are not verified and the slave has no pinned fingerprint,
     * only the first time for a given slave name. Calling this records the warning.
     *
     * @param slaveName name of the slave
     * @param pinned    the slave's pinned fingerprint, or null/empty when none is pinned
     * @return true if a warning must be logged now
     */
    boolean shouldWarn(String slaveName, String pinned) {
        if (!_verificationDisabled || isPinned(pinned)) {
            return false;
        }
        return _warned.add(slaveName.toLowerCase(Locale.ROOT));
    }

    /**
     * Logs a warning for a slave that connected without a pinned fingerprint, once per slave.
     *
     * @param cert the certificate the slave presented, or null if it presented none
     */
    public void slaveConnected(String slaveName, String pinned, X509Certificate cert) {
        if (!shouldWarn(slaveName, pinned)) {
            return;
        }
        String fingerprint = null;
        if (cert != null) {
            try {
                fingerprint = SlaveCertificatePin.fingerprint(cert);
            } catch (CertificateEncodingException e) {
                logger.debug("Unable to read the client certificate of slave {}", slaveName, e);
            }
        }
        if (fingerprint != null) {
            logger.warn("Slave {} has no pinned certificate fingerprint: its TLS certificate is not checked "
                    + "(slavemanager.ssl.verification_mode=none). To only accept this certificate, run: "
                    + "SITE SLAVE {} SET {} {}", slaveName, slaveName, SlaveCertificatePin.PROPERTY, fingerprint);
        } else {
            logger.warn("Slave {} has no pinned certificate fingerprint and presented no TLS client certificate: "
                    + "its certificate is not checked (slavemanager.ssl.verification_mode=none). Give the slave a "
                    + "keystore (master.ssl.keystore.path in slave.conf) and keep "
                    + "slavemanager.ssl.client_authentication at optional or required to see and pin its "
                    + "fingerprint", slaveName);
        }
    }

    /**
     * Per slave decision for a slave that uses the master's own TLS key: true the first time for a given slave
     * name. Calling this records the warning.
     */
    boolean shouldWarnSameKey(String slaveName, boolean sameKey) {
        return sameKey && _warnedSameKey.add(slaveName.toLowerCase(Locale.ROOT));
    }

    /**
     * Logs a warning, once per slave, when the slave presented the same TLS key as the master: a copy of the
     * master's keystore is on that slave.
     */
    public void slaveKeyChecked(String slaveName, boolean sameKey) {
        if (shouldWarnSameKey(slaveName, sameKey)) {
            logger.warn("Slave {} uses the same TLS key as the master (a copy of the master's keystore): this defeats "
                    + "certificate checks and pinning: anyone with that slave's files can pose as the master to slaves "
                    + "that check its certificate, and to FTP clients that pinned it. {}", slaveName,
                    SharedTlsKey.ADVICE);
        }
    }
}
