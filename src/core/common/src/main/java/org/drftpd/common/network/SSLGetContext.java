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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.UnrecoverableKeyException;
import java.util.Arrays;
import java.util.Properties;

/**
 * Builds the SSLContext used for the FTP-facing TLS connections (control and data) on the master
 * and for the data transfers on a slave.
 * <p>
 * The keystore is read from <tt>ssl.keystore.path</tt> and <tt>ssl.keystore.password</tt> in
 * master.conf / slave.conf. When a key is missing the historical default is used
 * ({@value #DEFAULT_KEYSTORE_PATH} and {@value #DEFAULT_KEYSTORE_PASSWORD}), so installations that
 * did not configure anything keep working unchanged.
 *
 * @author mog
 * @version $Id$
 */
public class SSLGetContext {

    public static final String KEYSTORE_PATH_KEY = "ssl.keystore.path";

    public static final String KEYSTORE_PASSWORD_KEY = "ssl.keystore.password";

    public static final String DEFAULT_KEYSTORE_PATH = "config/drftpd.key";

    public static final String DEFAULT_KEYSTORE_PASSWORD = "drftpd";

    private static final Logger logger = LogManager.getLogger(SSLGetContext.class);

    static SSLContext _context = null;

    /**
     * @param cfg the main configuration (master.conf or slave.conf), may be null to use the defaults
     */
    public static synchronized SSLContext getSSLContext(Properties cfg) throws GeneralSecurityException, IOException {
        return getSSLContext(cfg, null);
    }

    /**
     * @param peerCheck the result of {@link DataTlsPeerCheck#fromConfig} when the caller already read the ssl.data.*
     *                  keys (the slave does at startup, before the first transfer needs this context), so that the CA
     *                  files are not read again; null to read them now
     */
    public static synchronized SSLContext getSSLContext(Properties cfg, TrustManager peerCheck)
            throws GeneralSecurityException, IOException {
        // Setup a new context if we do not have one already
        if (_context == null) {
            _context = createSSLContext(cfg, null, peerCheck);
        }

        return _context;
    }

    public static String getKeystorePath(Properties cfg) {
        String path = cfg == null ? null : cfg.getProperty(KEYSTORE_PATH_KEY);
        if (path == null || path.trim().isEmpty()) {
            return DEFAULT_KEYSTORE_PATH;
        }
        // trailing spaces in a .conf line are almost never meant to be part of the file name
        return path.trim();
    }

    public static String getKeystorePassword(Properties cfg) {
        String password = cfg == null ? null : cfg.getProperty(KEYSTORE_PASSWORD_KEY);
        // an explicitly configured value is used as is, only a missing key selects the default
        return password == null ? DEFAULT_KEYSTORE_PASSWORD : password;
    }

    /**
     * "master.conf" or "slave.conf", for the messages about the ssl.data.* keys: slave.conf always has
     * master.host (the slave cannot start without it), master.conf never has it.
     */
    private static String confName(Properties cfg) {
        if (cfg == null) {
            return "the configuration";
        }
        return cfg.getProperty("master.host") != null ? "slave.conf" : "master.conf";
    }

    static SSLContext createSSLContext(Properties cfg) throws GeneralSecurityException, IOException {
        return createSSLContext(cfg, null);
    }

    /**
     * @param baseDir directory a relative keystore path is resolved against, null for the working directory
     */
    static SSLContext createSSLContext(Properties cfg, Path baseDir) throws GeneralSecurityException, IOException {
        return createSSLContext(cfg, baseDir, null);
    }

    /**
     * @param peerCheck see {@link #getSSLContext(Properties, TrustManager)}
     */
    static SSLContext createSSLContext(Properties cfg, Path baseDir, TrustManager peerCheck)
            throws GeneralSecurityException, IOException {
        String path = getKeystorePath(cfg);
        String configuredPassword = getKeystorePassword(cfg);
        if (configuredPassword.isEmpty()) {
            throw new IOException("Cannot open keystore '" + path + "': " + KEYSTORE_PASSWORD_KEY
                    + " is empty, set it to the keystore password (or remove the key to use the default)");
        }
        char[] password = configuredPassword.toCharArray();
        Path keystoreFile = baseDir == null ? Paths.get(path) : baseDir.resolve(path);

        // This context serves FTP clients: AUTH TLS on the control connection and the data connections, on the
        // master and on the slaves. Its trust manager is only consulted when DrFTPD is the TLS client of a data
        // connection, with SSCN ON / CPSV for FXP between two sites: as TLS server, a client certificate
        // is only asked for in AUTH TLS with ssl.client_auth, and checked at login. By default it accepts every certificate, as it always did: other sites' certificates are
        // nearly always self-signed, so checking them against the JDK's CA list would break FXP. The FXP data is
        // then encrypted but the other site is not authenticated (see UPGRADING.txt and issue #756).
        // ssl.data.verification_mode=certificate with ssl.data.fingerprint.N (or ssl.data.certificate_authorities.N)
        // turns the check on, see DataTlsPeerCheck.
        // The slave -> master link does not use this context: it has master.ssl.verification_mode (slave.conf).
        TrustManager[] trustManagers = new TrustManager[]{
                peerCheck != null ? peerCheck : DataTlsPeerCheck.fromConfig(cfg, baseDir, confName(cfg))};

        KeyManagerFactory kmf = KeyManagerFactory.getInstance("PKIX");

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream fis = new FileInputStream(keystoreFile.toFile())) {
            ks.load(fis, password);
        } catch (java.io.FileNotFoundException e) {
            throw new IOException("Keystore '" + path + "' cannot be opened (" + KEYSTORE_PATH_KEY
                    + "), run genkey.sh / genkey.bat or set " + KEYSTORE_PATH_KEY + ": " + e.getMessage(), e);
        } catch (IOException e) {
            // a wrong password is reported by the JDK as an IOException caused by an UnrecoverableKeyException
            throw new IOException("Unable to open keystore '" + path + "', is " + KEYSTORE_PASSWORD_KEY
                    + " correct? (" + e.getMessage() + ")", e);
        }

        try {
            kmf.init(ks, password);
        } catch (UnrecoverableKeyException e) {
            UnrecoverableKeyException wrapped = new UnrecoverableKeyException("Unable to recover the key from keystore '"
                    + path + "', is " + KEYSTORE_PASSWORD_KEY + " correct? (" + e.getMessage() + ")");
            wrapped.initCause(e);
            throw wrapped;
        }

        SSLContext context = SSLContext.getInstance("TLSv1.3");
        context.init(kmf.getKeyManagers(), trustManagers, null);
        if (DataTlsPeerCheck.isChecking(trustManagers[0])) {
            logger.info("TLS data connections where this server is the client (SSCN ON / CPSV): the other site's "
                    + "certificate is {}", DataTlsPeerCheck.describe(trustManagers[0]));
        }
        logger.debug("Globally supported ciphers on this host are as follows: '{}'", Arrays.toString(context.createSSLEngine().getSupportedCipherSuites()));
        logger.debug("Globally supported protocols on this host are as follows: '{}'", Arrays.toString(context.createSSLEngine().getSupportedProtocols()));
        return context;
    }
}
