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
import org.drftpd.common.exceptions.SSLServiceException;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * TLS of the connection between master and slaves. The FTP connections do not use this class.
 * <p>
 * The master (slavemanager.ssl.*) and the slave (master.ssl.*) register their {@link TlsConfiguration} once at
 * startup, which reads the key and the trusted certificates. After that the factories make sockets that have the
 * protocols, cipher suites and checks of that configuration.
 */
public class SSLService {

    private static final Logger logger = LogManager.getLogger(SSLService.class);

    private static final SSLService SERVICE = new SSLService();

    /** What a registered configuration became: its context, and those of its cipher suites that Java supports. */
    private record Registered(SSLContext context, List<String> cipherSuites) {
    }

    private final Set<String> _prefixes = new HashSet<>();
    private final Map<TlsConfiguration, Registered> _registered = new HashMap<>();

    /** An own instance is for tests, see {@link #getSSLService()} */
    SSLService() {
    }

    public static SSLService getSSLService() {
        return SERVICE;
    }

    /**
     * @return true with verification_mode=none: any certificate of the other end is accepted
     */
    public static boolean isCertificateVerificationDisabled(TlsConfiguration config) {
        return !config.getVerificationMode().isCertificateVerificationEnabled();
    }

    /**
     * @return true when certificates are checked against certificate_authorities or truststore.path
     */
    public static boolean hasConfiguredTrust(TlsConfiguration config) {
        return config.hasConfiguredTrust();
    }

    /**
     * What the listener of the master asks of a slave. client_authentication=optional becomes required when
     * certificate authorities are configured: a slave without any certificate would get around their check.
     */
    public static TlsClientAuthentication effectiveClientAuth(TlsConfiguration config) {
        return isOptionalTreatedAsRequired(config)
                ? TlsClientAuthentication.REQUIRED : config.getClientAuthentication();
    }

    private static boolean isOptionalTreatedAsRequired(TlsConfiguration config) {
        return config.getClientAuthentication() == TlsClientAuthentication.OPTIONAL && hasConfiguredTrust(config);
    }

    /**
     * @param prefix prefix of the settings, ending with a dot
     * @return what to log at startup of the master when verification_mode is full, otherwise null
     */
    public static String serverHostnameNote(String prefix, TlsConfiguration config) {
        if (!config.getVerificationMode().isHostnameVerificationEnabled()) {
            return null;
        }
        return prefix + "verification_mode is full: the master has no host name to check the certificate of a slave "
                + "against, so it only checks that the certificate is trusted, like certificate";
    }

    /**
     * @param prefix prefix of the settings, ending with a dot
     * @return what to log at startup of the master when client_authentication=optional is treated as required (see
     * {@link #effectiveClientAuth}), otherwise null
     */
    public static String serverClientAuthNote(String prefix, TlsConfiguration config) {
        if (!isOptionalTreatedAsRequired(config)) {
            return null;
        }
        String setting = prefix + "client_authentication";
        return setting + " is optional, but certificate authorities are configured and " + prefix
                + "verification_mode is " + config.getVerificationMode().name().toLowerCase(Locale.ROOT)
                + ": treated as required, a slave that sends no certificate is refused. Set " + setting
                + "=required to keep this behaviour without this message";
    }

    /**
     * Reads the key and the certificates of a configuration, and checks its protocols and cipher suites. Nothing is
     * registered when this fails.
     *
     * @param prefix prefix of the settings, each can be registered once
     * @throws SSLServiceException if the prefix is already registered, Java does not know one of the protocols or
     *                             supports none of the cipher suites, or refuses the key or the certificates
     * @throws TlsConfigException  if a key or certificate file can't be used
     */
    public synchronized void registerSSLConfiguration(String prefix, TlsConfiguration config)
            throws SSLServiceException {
        if (_prefixes.contains(prefix)) {
            throw new SSLServiceException("Prefix " + prefix + " already registered");
        }
        logger.debug("{} uses {}", prefix, config);
        SSLContext context = createContext(config);
        SSLParameters supported = context.getSupportedSSLParameters();
        checkProtocols(prefix, config.getSupportedProtocols(), supported.getProtocols());
        List<String> suites = usableSuites(prefix, config.getCipherSuites(), supported.getCipherSuites());
        _registered.put(config, new Registered(context, suites));
        _prefixes.add(prefix);
    }

    private static SSLContext createContext(TlsConfiguration config) throws SSLServiceException {
        // null when no key is configured: this end has no certificate then
        KeyManager key = config.createKeyManager();
        TrustManager trust = config.createTrustManager();
        try {
            // The protocols are set on each socket
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(new KeyManager[]{key}, new TrustManager[]{trust}, null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new SSLServiceException("failed to initialize the SSLContext", e);
        }
    }

    private static void checkProtocols(String prefix, List<String> wanted, String[] supported)
            throws SSLServiceException {
        List<String> unknown = new ArrayList<>(wanted);
        unknown.removeAll(Arrays.asList(supported));
        if (!unknown.isEmpty()) {
            throw new SSLServiceException(prefix + "supported_protocols: no supported SSL/TLS protocol is called "
                    + unknown + ", this Java version has " + Arrays.toString(supported));
        }
    }

    private static List<String> usableSuites(String prefix, List<String> wanted, String[] supported)
            throws SSLServiceException {
        List<String> usable = new ArrayList<>(wanted);
        usable.retainAll(Arrays.asList(supported));
        if (usable.isEmpty()) {
            throw new SSLServiceException("none of the ciphers " + wanted + " are supported by this JVM");
        }
        if (usable.size() < wanted.size()) {
            List<String> unknown = new ArrayList<>(wanted);
            unknown.removeAll(usable);
            logger.error("{}cipher_suites: this Java version does not support {}, only these are used: {}",
                    prefix, unknown, usable);
        }
        return List.copyOf(usable);
    }

    /**
     * The sockets of a slave to its master. With verification_mode=full, the certificate must be valid for the host
     * the socket is created for or connected to.
     *
     * @throws SSLServiceException if the configuration is not registered
     */
    public SSLSocketFactory sslSocketFactory(TlsConfiguration config) throws SSLServiceException {
        Registered registered = registered(config);
        SSLParameters parameters = parameters(config, registered);
        if (config.getVerificationMode().isHostnameVerificationEnabled()) {
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
        }
        return new ClientSockets(registered.context().getSocketFactory(), parameters);
    }

    /**
     * The listeners of the master. The connections they accept have the same settings.
     *
     * @throws SSLServiceException if the configuration is not registered
     */
    public SSLServerSocketFactory sslServerSocketFactory(TlsConfiguration config) throws SSLServiceException {
        Registered registered = registered(config);
        return new Listeners(registered.context().getServerSocketFactory(), parameters(config, registered));
    }

    private synchronized Registered registered(TlsConfiguration config) throws SSLServiceException {
        Registered registered = _registered.get(Objects.requireNonNull(config, "TlsConfiguration cannot be null"));
        if (registered == null) {
            throw new SSLServiceException("This TLS configuration is not registered: " + config);
        }
        return registered;
    }

    private static SSLParameters parameters(TlsConfiguration config, Registered registered) {
        SSLParameters parameters = new SSLParameters(registered.cipherSuites().toArray(String[]::new),
                config.getSupportedProtocols().toArray(String[]::new));
        parameters.setUseCipherSuitesOrder(true);
        effectiveClientAuth(config).configure(parameters);
        return parameters;
    }

    /** Sockets of Java with our settings. A socket that can't have them is closed. */
    private static final class ClientSockets extends SSLSocketFactory {
        private final SSLSocketFactory _java;
        private final SSLParameters _parameters;

        ClientSockets(SSLSocketFactory java, SSLParameters parameters) {
            _java = java;
            _parameters = parameters;
        }

        private Socket configure(Socket socket) throws IOException {
            try {
                ((SSLSocket) socket).setSSLParameters(_parameters);
                return socket;
            } catch (RuntimeException e) {
                socket.close();
                throw e;
            }
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return _parameters.getCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return _java.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket() throws IOException {
            return configure(_java.createSocket());
        }

        @Override
        public Socket createSocket(Socket connected, String host, int port, boolean autoClose) throws IOException {
            return configure(_java.createSocket(connected, host, port, autoClose));
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return configure(_java.createSocket(host, port));
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            return configure(_java.createSocket(host, port, localHost, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return configure(_java.createSocket(host, port));
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
                throws IOException {
            return configure(_java.createSocket(address, port, localAddress, localPort));
        }
    }

    /** Listeners of Java with our settings. A listener that can't have them is closed. */
    private static final class Listeners extends SSLServerSocketFactory {
        private final SSLServerSocketFactory _java;
        private final SSLParameters _parameters;

        Listeners(SSLServerSocketFactory java, SSLParameters parameters) {
            _java = java;
            _parameters = parameters;
        }

        private ServerSocket configure(ServerSocket listener) throws IOException {
            try {
                ((SSLServerSocket) listener).setSSLParameters(_parameters);
                return listener;
            } catch (RuntimeException e) {
                listener.close();
                throw e;
            }
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return _parameters.getCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return _java.getSupportedCipherSuites();
        }

        @Override
        public ServerSocket createServerSocket() throws IOException {
            return configure(_java.createServerSocket());
        }

        @Override
        public ServerSocket createServerSocket(int port) throws IOException {
            return configure(_java.createServerSocket(port));
        }

        @Override
        public ServerSocket createServerSocket(int port, int backlog) throws IOException {
            return configure(_java.createServerSocket(port, backlog));
        }

        @Override
        public ServerSocket createServerSocket(int port, int backlog, InetAddress address) throws IOException {
            return configure(_java.createServerSocket(port, backlog, address));
        }
    }
}
