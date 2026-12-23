package org.drftpd.common.network;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import org.drftpd.common.exceptions.SSLServiceException;

import javax.net.ssl.*;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Supplier;

/**
 * This class is inspired by the SSLService class in elastic search x-pack module
 */
public class SSLService {

    private static final Logger logger = LogManager.getLogger(SSLService.class);

    protected static SSLService _service;

    /**
     * Mapping of setting prefixes to ssl configurations.
     * examples are: master.ssl, slavemanager.ssl
     * This is a handy generic way to find initialized ssl configurations
     */
    private final Map<String, TlsConfiguration> _sslConfigurations = new HashMap<>();
    private final Map<TlsConfiguration, SSLContext> _sslContexts = new HashMap<>();

    private static final Map<String, String> ORDERED_PROTOCOL_ALGORITHM_MAP;
    static {
        LinkedHashMap<String, String> protocolAlgorithmMap = new LinkedHashMap<>();
        protocolAlgorithmMap.put("TLSv1.3", "TLSv1.3");
        protocolAlgorithmMap.put("TLSv1.2", "TLSv1.2");
        protocolAlgorithmMap.put("TLSv1.1", "TLSv1.1");
        protocolAlgorithmMap.put("TLSv1", "TLSv1");
        protocolAlgorithmMap.put("SSLv3", "SSLv3");
        protocolAlgorithmMap.put("SSLv2", "SSL");
        protocolAlgorithmMap.put("SSLv2Hello", "SSL");
        ORDERED_PROTOCOL_ALGORITHM_MAP = Collections.unmodifiableMap(protocolAlgorithmMap);
    }

    /**
     * If you're creating a GlobalContext object and it's not part of a TestCase
     * you're not doing it correctly, GlobalContext is a Singleton
     */
    protected SSLService() {}

    public static SSLService getSSLService() {
        if (_service == null) {
            _service = new SSLService();
        }
        return _service;
    }

    /**
     * @return true when the configuration does not check the certificate of the remote end
     * (verification_mode=none)
     */
    public static boolean isCertificateVerificationDisabled(TlsConfiguration configuration) {
        return !configuration.getVerificationMode().isCertificateVerificationEnabled();
    }

    /**
     * @return true when certificates are checked against certificate authorities or a truststore set in the
     * configuration (certificate_authorities or truststore.path), not against the default trust store of the
     * Java runtime, and verification_mode is not none
     */
    public static boolean hasConfiguredTrust(TlsConfiguration configuration) {
        return configuration.hasConfiguredTrust();
    }

    /**
     * @return true when client_authentication=optional is treated as required: certificate_authorities or
     * truststore.path is set and verification_mode is not none, so client certificates are checked against
     * certificate authorities the admin chose. With optional alone a client that sends no certificate would
     * pass that check without a certificate.
     */
    public static boolean isOptionalClientAuthRequired(TlsConfiguration configuration) {
        return configuration.getClientAuthentication() == TlsClientAuthentication.OPTIONAL
                && hasConfiguredTrust(configuration);
    }

    /**
     * @return the client authentication a server with this configuration applies: required instead of optional
     * when {@link #isOptionalClientAuthRequired}, otherwise client_authentication as configured
     */
    public static TlsClientAuthentication effectiveClientAuth(TlsConfiguration configuration) {
        return isOptionalClientAuthRequired(configuration)
                ? TlsClientAuthentication.REQUIRED : configuration.getClientAuthentication();
    }

    /**
     * Startup note for the server side of a configuration (the master listening for slaves): a server has no
     * host name to check the certificate of a client against, so verification_mode=full checks the same as
     * certificate there.
     *
     * @param prefix setting prefix, e.g. "slavemanager.ssl."
     * @return the message to log, or null when verification_mode is not full
     */
    public static String serverHostnameNote(String prefix, TlsConfiguration configuration) {
        if (!configuration.getVerificationMode().isHostnameVerificationEnabled()) {
            return null;
        }
        return prefix + "verification_mode is full: the master has no host name to check the certificate of a "
                + "slave against, so it only checks that the certificate is trusted, like certificate";
    }

    /**
     * Startup note for the server side of a configuration when client_authentication=optional is treated as
     * required (see {@link #isOptionalClientAuthRequired}).
     *
     * @param prefix setting prefix, e.g. "slavemanager.ssl."
     * @return the message to log, or null when client_authentication is applied as configured
     */
    public static String serverClientAuthNote(String prefix, TlsConfiguration configuration) {
        if (!isOptionalClientAuthRequired(configuration)) {
            return null;
        }
        return prefix + "client_authentication is optional, but certificate authorities are configured and "
                + prefix + "verification_mode is "
                + configuration.getVerificationMode().name().toLowerCase(Locale.ROOT)
                + ": treated as required, a slave that sends no certificate is refused. Set " + prefix
                + "client_authentication=required to keep this behaviour without this message";
    }

    public void registerSSLConfiguration(String prefix, TlsConfiguration conf) throws SSLServiceException {
        if (_sslConfigurations.containsKey(prefix)) {
            throw new SSLServiceException("Prefix " + prefix + " already registered");
        }
        _sslConfigurations.put(prefix, conf);
        _sslContexts.put(conf, createSslContext(conf));
    }

    /**
     * Create a new {@link SSLSocketFactory} based on the provided configuration.
     * The socket factory will also properly configure the ciphers and protocols on each socket that is created.
     * With verification_mode=full the sockets check that the certificate of the server is valid for the host
     * they connect to (HTTPS endpoint identification): the host given to
     * {@link SSLSocketFactory#createSocket(Socket, String, int, boolean)}, or the address connected to.
     * @param configuration The SSL configuration to use. Typically obtained from {@link #getSSLConfiguration(String)}
     * @return Never {@code null}.
     */
    public SSLSocketFactory sslSocketFactory(TlsConfiguration configuration) throws SSLServiceException {
        SSLContext context = sslContext(configuration);
        SSLSocketFactory socketFactory = context.getSocketFactory();
        return new SecuritySSLSocketFactory(context::getSocketFactory, configuration.getSupportedProtocols().toArray(new String[0]),
                supportedCiphers(socketFactory.getSupportedCipherSuites(), configuration.getCipherSuites(), false), configuration.getClientAuthentication(),
                configuration.getVerificationMode().isHostnameVerificationEnabled());
    }

    /**
     * Create a new {@link SSLServerSocketFactory} based on the provided configuration.
     * The socket factory will also properly configure the ciphers and protocols on each socket that is created,
     * and client authentication as {@link #effectiveClientAuth} says.
     * @param configuration The SSL configuration to use. Typically obtained from {@link #getSSLConfiguration(String)}
     * @return Never {@code null}.
     */
    public SSLServerSocketFactory sslServerSocketFactory(TlsConfiguration configuration) throws SSLServiceException {
        SSLContext context = sslContext(configuration);
        SSLServerSocketFactory socketFactory = context.getServerSocketFactory();
        return new SecuritySSLServerSocketFactory(context::getServerSocketFactory, configuration.getSupportedProtocols().toArray(new String[0]),
                supportedCiphers(socketFactory.getSupportedCipherSuites(), configuration.getCipherSuites(), false), effectiveClientAuth(configuration));
    }

    /**
     * Creates an {@link SSLEngine} based on the provided configuration. This SSLEngine can be used for a connection that requires
     * hostname verification assuming the provided
     * host and port are correct. The SSLEngine created by this method is most useful for clients with hostname verification enabled
     *
     * @param configuration the ssl configuration
     * @param host          the host of the remote endpoint. If using hostname verification, this should match what is in the remote
     *                      endpoint's certificate
     * @param port          the port of the remote endpoint
     * @return {@link SSLEngine}
     * @see #getSSLConfiguration(String)
     */
    public SSLEngine createSSLEngine(TlsConfiguration configuration, String host, int port) throws SSLServiceException {
        SSLContext sslContext = sslContext(configuration);
        SSLEngine sslEngine = sslContext.createSSLEngine(host, port);
        String[] ciphers = supportedCiphers(sslEngine.getSupportedCipherSuites(), configuration.getCipherSuites(), false);
        String[] supportedProtocols = configuration.getSupportedProtocols().toArray(new String[0]);
        SSLParameters parameters = new SSLParameters(ciphers, supportedProtocols);
        if (configuration.getVerificationMode().isHostnameVerificationEnabled() && host != null ) {
            // By default, an SSLEngine will not perform hostname verification. In order to perform hostname verification
            // we need to specify a EndpointIdentificationAlgorithm. We use the HTTPS algorithm to prevent against
            // man in the middle attacks for all of our connections.
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
        }
        // we use the cipher suite order so that we can prefer the ciphers we set first in the list
        parameters.setUseCipherSuitesOrder(true);
        effectiveClientAuth(configuration).configure(parameters);

        // many SSLEngine options can be configured using either SSLParameters or direct methods on the engine itself, but there is one
        // tricky aspect; if you set a value directly on the engine and then later set the SSLParameters the value set directly on the
        // engine will be overwritten by the value in the SSLParameters
        logger.debug("SSLEngine SSLParameters have been setup as {}", SSLParametersToString(parameters));
        sslEngine.setSSLParameters(parameters);
        return sslEngine;
    }

    /**
     * Indicates whether client authentication is enabled for a particular configuration
     */
    public boolean isSSLClientAuthEnabled(TlsConfiguration sslConfiguration) {
        Objects.requireNonNull(sslConfiguration, "TlsConfiguration cannot be null");
        return sslConfiguration.getClientAuthentication().enabled();
    }

    /**
     * Returns the {@link SSLContext} for the configuration. Mainly used for testing
     */
    public SSLContext sslContext(TlsConfiguration configuration) {
        Objects.requireNonNull(configuration, "TlsConfiguration cannot be null");
        return _sslContexts.get(configuration);
    }

    /**
     * Accessor to the loaded ssl configuration objects at the current point in time. This is useful for testing
     */
    Collection<TlsConfiguration> getLoadedSSLConfigurations() {
        return Set.copyOf(_sslContexts.keySet());
    }

    /**
     * Returns the intersection of the supported ciphers with the requested ciphers. This method will also optionally log if unsupported
     * ciphers were requested.
     *
     * @throws IllegalArgumentException if no supported ciphers are in the requested ciphers
     */
    public String[] supportedCiphers(String[] supportedCiphers, List<String> requestedCiphers, boolean log) throws SSLServiceException {
        List<String> supportedCiphersList = new ArrayList<>(requestedCiphers.size());
        List<String> unsupportedCiphers = new LinkedList<>();
        boolean found;
        for (String requestedCipher : requestedCiphers) {
            found = false;
            for (String supportedCipher : supportedCiphers) {
                if (supportedCipher.equals(requestedCipher)) {
                    found = true;
                    supportedCiphersList.add(requestedCipher);
                    break;
                }
            }

            if (!found) {
                unsupportedCiphers.add(requestedCipher);
            }
        }

        if (supportedCiphersList.isEmpty()) {
            throw new SSLServiceException("none of the ciphers " + Arrays.toString(requestedCiphers.toArray()) + " are supported by this JVM");
        }

        if (log && !unsupportedCiphers.isEmpty()) {
            logger.error("unsupported ciphers [{}] were requested but cannot be used in this JVM, however there are supported ciphers " +
                    "that will be used [{}]. If you are trying to use ciphers with a key length greater than 128 bits on an Oracle JVM, " +
                    "you will need to install the unlimited strength JCE policy files.", unsupportedCiphers, supportedCiphersList);
        }

        return supportedCiphersList.toArray(new String[0]);
    }

    /**
     * Creates an {@link SSLContext} based on the provided configuration
     *
     * @param sslConfiguration the configuration to use for context creation
     * @return the created SSLContext
     */
    private SSLContext createSslContext(TlsConfiguration sslConfiguration) throws SSLServiceException {
        logger.debug("using ssl settings [{}]", sslConfiguration);
        return createSslContext(sslConfiguration.createKeyManager(), sslConfiguration.createTrustManager(), sslConfiguration);
    }

    /**
     * Creates an {@link SSLContext} based on the provided configuration and trust/key managers
     *
     * @param sslConfiguration the configuration to use for context creation
     * @param keyManager       the key manager to use
     * @param trustManager     the trust manager to use
     * @return the created SSLContext
     */
    private SSLContext createSslContext(X509ExtendedKeyManager keyManager, X509ExtendedTrustManager trustManager,
                                        TlsConfiguration sslConfiguration) throws SSLServiceException {
        // Initialize sslContext
        try {
            SSLContext sslContext = SSLContext.getInstance(sslContextAlgorithm(sslConfiguration.getSupportedProtocols()));
            sslContext.init(new X509ExtendedKeyManager[]{keyManager}, new X509ExtendedTrustManager[]{trustManager}, null);

            // check the supported ciphers and log them here to prevent spamming logs on every call
            supportedCiphers(sslContext.getSupportedSSLParameters().getCipherSuites(), sslConfiguration.getCipherSuites(), true);

            return sslContext;
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            throw new SSLServiceException("failed to initialize the SSLContext", e);
        }
    }

    /**
     * This socket factory wraps an existing SSLSocketFactory and sets the protocols and ciphers on each SSLSocket after it is created. This
     * is needed even though the SSLContext is configured properly as the configuration does not flow down to the sockets created by the
     * SSLSocketFactory obtained from the SSLContext.
     */
    private static class SecuritySSLSocketFactory extends SSLSocketFactory {

        private final Supplier<SSLSocketFactory> _delegateSupplier;
        private final String[] _supportedProtocols;
        private final String[] _ciphers;
        private final TlsClientAuthentication _clientAuthMode;
        private final boolean _hostnameVerification;

        private volatile SSLSocketFactory _delegate;

        SecuritySSLSocketFactory(Supplier<SSLSocketFactory> delegateSupplier, String[] supportedProtocols, String[] ciphers,
                                 TlsClientAuthentication clientAuthMode, boolean hostnameVerification) {
            _delegateSupplier = delegateSupplier;
            _delegate = _delegateSupplier.get();
            _supportedProtocols = supportedProtocols;
            _ciphers = ciphers;
            _clientAuthMode = clientAuthMode;
            _hostnameVerification = hostnameVerification;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return _ciphers;
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return _delegate.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket() throws IOException {
            //SSLSocket sslSocket = createWithPermissions(delegate::createSocket);
            SSLSocket sslSocket = (SSLSocket) _delegate.createSocket();
            configureSSLSocket(sslSocket);
            return sslSocket;
        }

        @Override
        public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
            SSLSocket sslSocket = (SSLSocket) _delegate.createSocket(socket, host, port, autoClose);
            configureSSLSocket(sslSocket);
            return sslSocket;
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            SSLSocket sslSocket = (SSLSocket) _delegate.createSocket(host, port);
            configureSSLSocket(sslSocket);
            return sslSocket;
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            SSLSocket sslSocket = (SSLSocket) _delegate.createSocket(host, port, localHost, localPort);
            configureSSLSocket(sslSocket);
            return sslSocket;
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            SSLSocket sslSocket = (SSLSocket) _delegate.createSocket(host, port);
            configureSSLSocket(sslSocket);
            return sslSocket;
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
            SSLSocket sslSocket = (SSLSocket) _delegate.createSocket(address, port, localAddress, localPort);
            configureSSLSocket(sslSocket);
            return sslSocket;
        }

        public void reload() {
            _delegate = _delegateSupplier.get();
        }

        private void configureSSLSocket(SSLSocket socket) {
            SSLParameters parameters = new SSLParameters(_ciphers, _supportedProtocols);
            // we use the cipher suite order so that we can prefer the ciphers we set first in the list
            parameters.setUseCipherSuitesOrder(true);
            _clientAuthMode.configure(parameters);
            if (_hostnameVerification) {
                // verification_mode=full: like createSSLEngine(), check that the certificate of the server is
                // valid for the host connected to. Without it full would only check the chain, like certificate.
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
            }
            logger.debug("Socket SSLParameters have been setup as {}", SSLParametersToString(parameters));
            socket.setSSLParameters(parameters);
        }
    }

    /**
     * This socket factory wraps an existing SSLSocketFactory and sets the protocols and ciphers on each SSLSocket after it is created. This
     * is needed even though the SSLContext is configured properly as the configuration does not flow down to the sockets created by the
     * SSLSocketFactory obtained from the SSLContext.
     */
    private static class SecuritySSLServerSocketFactory extends SSLServerSocketFactory {

        private final Supplier<SSLServerSocketFactory> _delegateSupplier;
        private final String[] _supportedProtocols;
        private final String[] _ciphers;
        private final TlsClientAuthentication _clientAuthMode;

        private volatile SSLServerSocketFactory _delegate;

        SecuritySSLServerSocketFactory(Supplier<SSLServerSocketFactory> delegateSupplier, String[] supportedProtocols, String[] ciphers, TlsClientAuthentication clientAuthMode) {
            _delegateSupplier = delegateSupplier;
            _delegate = _delegateSupplier.get();
            _supportedProtocols = supportedProtocols;
            _ciphers = ciphers;
            _clientAuthMode = clientAuthMode;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return _ciphers;
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return _delegate.getSupportedCipherSuites();
        }

        @Override
        public ServerSocket createServerSocket(int port) throws IOException {
            SSLServerSocket sslServerSocket = (SSLServerSocket) _delegate.createServerSocket(port);
            configureSSLServerSocket(sslServerSocket);
            return sslServerSocket;
        }

        @Override
        public ServerSocket createServerSocket(int port, int backlog) throws IOException {
            SSLServerSocket sslServerSocket = (SSLServerSocket) _delegate.createServerSocket(port, backlog);
            configureSSLServerSocket(sslServerSocket);
            return sslServerSocket;
        }

        @Override
        public ServerSocket createServerSocket(int port, int backlog, InetAddress ifAddress) throws IOException {
            SSLServerSocket sslServerSocket = (SSLServerSocket) _delegate.createServerSocket(port, backlog, ifAddress);
            configureSSLServerSocket(sslServerSocket);
            return sslServerSocket;
        }

        public void reload() {
            this._delegate = _delegateSupplier.get();
        }

        private void configureSSLServerSocket(SSLServerSocket socket) {
            SSLParameters parameters = new SSLParameters(_ciphers, _supportedProtocols);
            // we use the cipher suite order so that we can prefer the ciphers we set first in the list
            parameters.setUseCipherSuitesOrder(true);
            _clientAuthMode.configure(parameters);
            logger.debug("ServerSocket SSLParameters have been setup as {}", SSLParametersToString(parameters));
            socket.setSSLParameters(parameters);
        }
    }

    public TlsConfiguration getSSLConfiguration(String contextName) {
        if (contextName.endsWith(".")) {
            contextName = contextName.substring(0, contextName.length() - 1);
        }
        final TlsConfiguration configuration = _sslConfigurations.get(contextName);
        if (configuration == null) {
            logger.warn("Cannot find SSL configuration for context {}. Known contexts are: {}", contextName,
                    Arrays.toString(_sslConfigurations.keySet().toArray()));
        }
        return configuration;
    }

    /**
     * Maps the supported protocols to an appropriate ssl context algorithm. We make an attempt to use the "best" algorithm when
     * possible. The names in this method are taken from the
     * <a href="https://docs.oracle.com/en/java/javase/15/docs/specs/security/standard-names.html#sslcontext-algorithms">Java Security
     * Standard Algorithm Names Documentation for Java 15</a>.
     */
    private static String sslContextAlgorithm(List<String> supportedProtocols) {
        if (supportedProtocols.isEmpty()) {
            throw new IllegalArgumentException("no SSL/TLS protocols have been configured");
        }
        for (Map.Entry<String, String> entry : ORDERED_PROTOCOL_ALGORITHM_MAP.entrySet()) {
            if (supportedProtocols.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        throw new IllegalArgumentException("no supported SSL/TLS protocol was found in the configured supported protocols: "
                + supportedProtocols);
    }

    public static String SSLParametersToString(SSLParameters params) {
        return params.getClass().getSimpleName() + '{' +
                "CipherSuites=" + Arrays.toString(params.getCipherSuites()) +
                ", Protocols=" + Arrays.toString(params.getProtocols()) +
                ", ApplicationProtocols=" + Arrays.toString(params.getApplicationProtocols()) +
                ", EndpointIdentificationAlgorithm=" + params.getEndpointIdentificationAlgorithm() +
                ", EnableRetransmissions=" + params.getEnableRetransmissions() +
                ", NeedClientAuth=" + params.getNeedClientAuth() +
                ", UseCipherSuitesOrder=" + params.getUseCipherSuitesOrder() +
                ", WantClientAuth=" + params.getWantClientAuth() +
                ", MaximumPacketSize=" + params.getMaximumPacketSize() +
                '}';
    }
}