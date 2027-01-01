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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.event.AnnotationProcessor;
import org.drftpd.master.event.EventSubscriber;
import org.drftpd.common.extensibility.ServiceTypes;
import org.drftpd.common.misc.CaseInsensitiveConcurrentHashMap;
import org.drftpd.common.misc.CaseInsensitiveHashMap;
import org.drftpd.common.network.TlsConfigException;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.common.util.Version;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandManagerInterface;
import org.drftpd.master.commands.CommandRequestInterface;
import org.drftpd.master.commands.CommandResponseInterface;
import org.drftpd.master.event.ReloadEvent;
import org.drftpd.master.exceptions.FatalException;
import org.drftpd.master.sitebot.blowfish.DecryptedText;
import org.drftpd.master.sitebot.commands.UserHandler;
import org.drftpd.master.sitebot.config.AnnounceConfig;
import org.drftpd.master.sitebot.config.ChannelConfig;
import org.drftpd.master.sitebot.config.ServerConfig;
import org.drftpd.master.sitebot.config.SiteBotConfig;
import org.drftpd.master.sitebot.event.InviteEvent;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.util.LogMasker;
import org.drftpd.master.vfs.DirectoryHandle;

import javax.net.SocketFactory;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.X509ExtendedKeyManager;
import java.io.*;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.UnsupportedCharsetException;
import java.nio.file.InvalidPathException;
import java.util.*;
import java.util.Map.Entry;
import java.util.concurrent.*;

/**
 * @author Modified from PircBot by Paul James Mutton, http://www.jibble.org/
 * @author djb61
 * @version $Id$
 */
public class SiteBot implements ReplyConstants, Runnable {

    public static final Map<String, Object> GLOBAL_ENV = new HashMap<>();
    private static final Logger logger = LogManager.getLogger(SiteBot.class);
    private static final String themeDir = "config/themes/irc";
    private static final Object CHANNELS_LOCK = new Object();

    static {
        GLOBAL_ENV.put("bold", "\u0002");
        GLOBAL_ENV.put("coloroff", "\u000f");
        GLOBAL_ENV.put("color", "\u0003");
        GLOBAL_ENV.put("underline", "\u001f");
    }

    // Configuration
    private final String _confDir;
    private SiteBotConfig _config = null;
    private String _name;
    // Connection stuff.
    private InputThread _inputThread = null;
    private OutputThread _outputThread = null;
    private Charset _charset = Charset.defaultCharset();
    private InetAddress _inetAddress = null;
    // Details about the last server that we connected to.
    private String _server = null;
    private int _port = -1;
    private String _password = null;
    // Outgoing message stuff.
    private final org.drftpd.master.sitebot.Queue _outQueue = new Queue();
    private final CaseInsensitiveConcurrentHashMap<String, OutputWriter> _writers = new CaseInsensitiveConcurrentHashMap<>();
    private ThreadPoolExecutor _pool;
    // A HashMap of channels that points to a selfreferential HashMap of
    // User objects (used to remember which users are in which channels).
    private CaseInsensitiveHashMap<String, HashMap<IrcUser, IrcUser>> _channels = new CaseInsensitiveHashMap<>();
    // A HashMap to temporarily store channel topics when we join them
    // until we find out who set that topic.
    private final HashMap<String, String> _topics = new HashMap<>();
    // A HashMap of nicknames of which we know details about, such as the
    // corresponding ftp user. An entry only applies to the nick!user@host it was
    // created for, see getUserDetails(). Synchronize on it when changing it.
    private final CaseInsensitiveHashMap<String, UserDetails> _users = new CaseInsensitiveHashMap<>();
    // Entries of _users not looked up for this long are dropped and built again when needed
    static final long USER_IDLE_TIMEOUT_MILLIS = 6L * 60L * 60L * 1000L;
    // How often getUserDetails() looks for entries of _users to drop
    static final long USER_SWEEP_INTERVAL_MILLIS = 10L * 60L * 1000L;
    private long _lastUserSweep = System.currentTimeMillis();
    // Nicks invited with SITE INVITE / !invite whose WHOIS reply we wait for, to store
    // their ident for the ftp user that invited them
    private final CaseInsensitiveHashMap<String, PendingInvite> _pendingInvites = new CaseInsensitiveHashMap<>();
    static final long PENDING_INVITE_TIMEOUT_MILLIS = 5L * 60L * 1000L;

    private record PendingInvite(String ftpUser, long time) {
    }
    // A HashMap of BlowfishManager objects for channels we are aware of
    private final CaseInsensitiveHashMap<String, BlowfishManager> _ciphers = new CaseInsensitiveHashMap<>();
    /*
     * DH1080 exchanges started by the bot, kept whilst we wait for the
     * response. Used from the IRC input thread and from command threads.
     */
    private final DH1080Exchanges _dh1080 = new DH1080Exchanges();
    /** Longest argument of a CTCP PING that is sent back, clients use a short time stamp */
    static final int MAX_CTCP_PING_LENGTH = 80;
    /*
     * Limits for what other IRC users can make the bot do, requests over the limit are dropped.
     * The senders are told apart by host: nick and user are free to choose. A single host never uses
     * up a limit for all senders, neither at once nor in the long run. Users linked to an ftp user
     * don't share a limit with strangers, except for the CTCP replies: the ircd counts all of them.
     */
    // CTCP replies do not go through the output queue, so they must stay well below what an ircd
    // accepts from a client next to the queue (a few lines at once, then about one per 2 seconds)
    RateLimiter _ctcpLimiter = new RateLimiter(5, 3_000L, 4, 10_000L, RateLimiter::monotonicMillis);
    // DH1080_INIT: a key computation and a reply each
    RateLimiter _dh1080InitLimiter = new RateLimiter(10, 5_000L, 3, 20_000L, RateLimiter::monotonicMillis);
    // The same from users linked to an ftp user
    RateLimiter _linkedDh1080InitLimiter = new RateLimiter(100, 1_000L, 3, 20_000L, RateLimiter::monotonicMillis);
    // The hint to set a key, sent to users who write to the bot unencrypted
    RateLimiter _keyHintLimiter = new RateLimiter(5, 5_000L, 3, 20_000L, RateLimiter::monotonicMillis);
    RateLimiter _linkedKeyHintLimiter = new RateLimiter(100, 1_000L, 3, 20_000L, RateLimiter::monotonicMillis);
    // Private commands from users who are not linked to an ftp user
    RateLimiter _unlinkedCommandLimiter = new RateLimiter(20, 1_000L, 5, 5_000L, RateLimiter::monotonicMillis);
    // JOIN after an invite. Counted per channel, whoever invites: ChanServ may invite the bot to
    // all its channels at once
    RateLimiter _inviteLimiter = new RateLimiter(100, 1_000L, 3, 10_000L, RateLimiter::monotonicMillis);
    // Command Manager to use for executing commands
    private HashMap<String, Properties> _cmds;
    private CommandManagerInterface _commandManager;
    // An ArrayList to hold references to announce plugins we have connected
    private final ArrayList<AbstractAnnouncer> _announcers = new ArrayList<>();
    private AnnounceConfig _announceConfig = null;
    private final ArrayList<String> _eventTypes = new ArrayList<>();

    // ArrayList to hold Listeners
    private List<ListenerInterface> _listeners = new ArrayList<>();

    // Default settings for the PircBot.
    private final String _version = Version.getFullVersion();
    private String _nick = null;
    private String _ctcpVersion = "DrFTPD SiteBot ";
    private String _finger = "You ought to be arrested for fingering a bot!";
    private volatile String _hostMask = null;
    private boolean _isTerminated = false;
    private boolean _userDisconnected = false;

    /** Upper bound of the delay between connection attempts after consecutive SASL failures. */
    static final long MAX_SASL_RETRY_DELAY_MILLIS = 60L * 60L * 1000L;
    /** Lower bound of the SASL backoff base, so that connect.delay=0 cannot hammer the services. */
    static final long MIN_SASL_RETRY_BASE_MILLIS = 1000L;
    // Consecutive SASL failures with sasl.required=true, reset on a successful SASL login
    private int _saslFailures = 0;
    // Servers with sasl.required=false that did not accept the client certificate: the next attempt goes without it
    // and without SASL, the one after that tries it again
    private final Set<ServerConfig> _withoutClientCert = new HashSet<>();

    /** Result of a single connection attempt, see {@link #connectOnce()}. */
    private enum ConnectOutcome { CONNECTED, CONNECTION_FAILED, SASL_FAILED }

    // A HashMap to store the available prefixes and associated mode operator
    private HashMap<String, String> _userPrefixes = new HashMap<>();
    // prefixes as delivered from the server .. highest to lowest - default to
    // op/voice
    private final String _channelPrefixes = "#&+!";

    public SiteBot(String confDir) throws FatalException {
        _confDir = confDir;
    }

    public void run() {
        Properties cfg = ConfigLoader.loadPluginConfig(_confDir + "irc.conf");
        _config = new SiteBotConfig(cfg);

        // set a default mode/prefix for the users in case the server doesn't have it
        // defined properly
        // default to PREFIX=(ov)@+
        _userPrefixes.put("o", "@");
        _userPrefixes.put("v", "+");

        // Set CTCP responses if defined in config
        String finger = _config.getCTCPFinger();
        if (finger != null && !finger.equals("")) {
            _finger = finger;
        }
        String version = _config.getCTCPVersion();
        if (version != null && !version.equals("")) {
            _ctcpVersion = version;
        } else {
            _ctcpVersion = _ctcpVersion + _version;
        }

        // Set internal name
        _name = _config.getBotName();

        // Set thread name to the internal bot name to aid debugging
        Thread.currentThread().setName(_name);

        // Load commands config and get/initialise a command manager with them
        loadCommands();
        _commandManager = GlobalContext.getGlobalContext().createCommandManager();
        _commandManager.initialize(_cmds, themeDir);

        // Initialise the thread pool for executing commands
        int maxCommands = _config.getCommandsMax();
        if (_config.getCommandsQueue()) {
            _pool = new ThreadPoolExecutor(maxCommands, maxCommands, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                    new CommandThreadFactory(), new ThreadPoolExecutor.AbortPolicy());
        } else if (_config.getCommandsBlock()) {
            _pool = new ThreadPoolExecutor(maxCommands, maxCommands, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(),
                    new CommandThreadFactory(), new ThreadPoolExecutor.AbortPolicy());
        } else {
            throw new FatalException("commands.full has an invalid value in irc.conf");
        }

        try {
            setEncoding(_config.getCharset());
            keepConnecting(false);
        } catch (Exception e) {
            logger.warn("Error connecting to server", e);
        }

        // Find and start announcers
        loadAnnouncers(_confDir);

        // Find all Bot Listeners
        loadListeners();

        // Subscribe to events
        AnnotationProcessor.process(this);
    }

    /**
     * Attempt to connect to the specified IRC server using the supplied
     * password.
     * The onConnect method is called upon success.
     *
     * @throws IOException               if it was not possible to connect to the
     *                                   server.
     * @throws IrcException              if the server would not let us join it.
     * @throws NickAlreadyInUseException if our nick is already in use on the
     *                                   server.
     */
    /**
     * How many alternative nicks to try with autonick before giving up, so a server that rejects
     * every nick cannot keep the bot in a loop.
     */
    static final int MAX_AUTONICK_TRIES = 50;

    /**
     * Returns our host mask after a 396 reply ("<nick> <host> :is now your displayed host",
     * some servers send "<user>@<host>"), or null if the reply or the current mask cannot be read.
     */
    static String hostMaskAfterHostHidden(String hostMask, String response) {
        if (hostMask == null || response == null) {
            return null;
        }
        String[] parts = response.split(" ");
        int at = hostMask.indexOf('@');
        if (parts.length < 2 || parts[1].isEmpty() || parts[1].startsWith(":") || at < 0) {
            return null;
        }
        String host = parts[1];
        if (host.contains("@")) {
            int bang = hostMask.indexOf('!');
            return bang < 0 ? null : hostMask.substring(0, bang + 1) + host;
        }
        return hostMask.substring(0, at + 1) + host;
    }

    /**
     * Returns the nick the server says is in use, from a 433 reply
     * (":server 433 <current nick or *> <nick> :Nickname is already in use"), or null.
     */
    static String getNickFromNickInUse(String line) {
        String[] parts = line.split(" ");
        if (parts.length < 4) {
            return null;
        }
        return parts[3];
    }

    /**
     * The nick to try for the given attempt: the configured nick followed by the attempt number,
     * with the configured nick shortened so the result fits in <tt>maxLength</tt> (0 = unknown).
     */
    static String getAutoNick(String baseNick, int tries, int maxLength) {
        String suffix = Integer.toString(tries);
        if (maxLength > 0 && baseNick.length() + suffix.length() > maxLength) {
            int keep = Math.max(1, maxLength - suffix.length());
            baseNick = baseNick.substring(0, Math.min(keep, baseNick.length()));
        }
        return baseNick + suffix;
    }

    public final synchronized void connect() throws IOException, IrcException, NickAlreadyInUseException {
        // Failed attempts are retried in this loop (next server in the list) instead of recursing
        // through reconnect(), so that repeated failures do not grow the stack.
        while (true) {
            ConnectOutcome outcome;
            try {
                outcome = connectOnce();
            } catch (IOException | IrcException | RuntimeException e) {
                dropFailedConnection();
                throw e;
            }
            if (outcome == ConnectOutcome.CONNECTED) {
                return;
            }
            if (outcome == ConnectOutcome.SASL_FAILED) {
                // Back off exponentially so a wrong password does not get the account locked or the bot banned
                _saslFailures++;
                long delay = saslRetryDelay(_config.getConnectDelay(), _saslFailures);
                logger.warn("SASL failed {} time(s) in a row, next connection attempt in {} seconds",
                        _saslFailures, delay / 1000);
                try {
                    wait(delay);
                } catch (InterruptedException e) {
                    // do nothing
                }
            } else if (!_userDisconnected) {
                // Same delay as reconnect()
                try {
                    wait(_config.getConnectDelay());
                } catch (InterruptedException e) {
                    // do nothing
                }
            }
        }
    }

    /**
     * Connects like {@link #connect()}, and tries again when the attempt ends in an error (the server resets the
     * connection during the login, or refuses it, for example because the nick is not available). Each failure in a
     * row doubles the delay, see {@link #saslRetryDelay}, so a server that has banned the bot is left alone.
     * Returns when the bot is connected, by this or by SITE IRC connect, or must not be.
     *
     * @param lostConnection true to wait connect.delay before the first attempt
     */
    synchronized void keepConnecting(boolean lostConnection) {
        int failures = 0;
        long delay = lostConnection ? _config.getConnectDelay() : 0;
        while (true) {
            if (delay > 0) {
                try {
                    wait(delay);
                } catch (InterruptedException e) {
                    // do nothing
                }
            }
            if (_isTerminated || _userDisconnected || isConnected()) {
                return;
            }
            try {
                connect();
                return;
            } catch (Exception e) {
                failures++;
                delay = saslRetryDelay(_config.getConnectDelay(), failures);
                logger.warn("Error connecting to server, next attempt in {} seconds", delay / 1000, e);
            }
        }
    }

    /**
     * Closes what a failed {@link #connectOnce()} left open, otherwise the bot looks connected.
     */
    private void dropFailedConnection() {
        if (_inputThread != null) {
            _inputThread.dispose();
            _inputThread = null;
        }
        if (_outputThread != null) {
            _outputThread.interrupt();
            _outputThread = null;
        }
    }

    /**
     * Delay before the next connection attempt after consecutive SASL failures:
     * connect.delay (at least {@link #MIN_SASL_RETRY_BASE_MILLIS}) doubled for every failure after the
     * first one, capped at {@link #MAX_SASL_RETRY_DELAY_MILLIS} (but never below connect.delay).
     *
     * @param connectDelayMillis  the configured connect.delay in milliseconds
     * @param consecutiveFailures number of consecutive SASL failures, including the one just seen
     */
    static long saslRetryDelay(long connectDelayMillis, int consecutiveFailures) {
        long base = Math.max(connectDelayMillis, MIN_SASL_RETRY_BASE_MILLIS);
        if (base >= MAX_SASL_RETRY_DELAY_MILLIS) {
            return base;
        }
        int exponent = Math.max(0, consecutiveFailures - 1);
        if (exponent >= 62 || base > (MAX_SASL_RETRY_DELAY_MILLIS >> exponent)) {
            return MAX_SASL_RETRY_DELAY_MILLIS;
        }
        return Math.min(base << exponent, MAX_SASL_RETRY_DELAY_MILLIS);
    }

    /**
     * @return what to check after a failed TLS handshake with a server whose certificate is verified or
     * pinned, null when the certificate is not checked (the failure is then not a verification failure)
     */
    static String tlsFailureHint(ServerConfig serverConfig, ServerConfig.TlsTrust trust) {
        String key = serverConfig.getIndex() > 0 ? "server." + serverConfig.getIndex() : "server.N";
        return switch (trust) {
            case VERIFIED -> "The certificate must chain to a CA trusted by the Java runtime (or be in"
                    + " config/plugins/irc/certs with ssl.strictTrust=true) and be valid for the configured host name "
                    + serverConfig.getHostName() + ". For a self-signed certificate set " + key
                    + ".ssl.fingerprint, or " + key + ".ssl.verify=false"
                    + (serverConfig.isSaslEnabled() ? " and " + key + ".sasl.allow_insecure_tls=true" : "")
                    + " to skip verification. Trying the next server";
            case PINNED -> "Only the certificate pinned with " + key + ".ssl.fingerprint is accepted. Trying the next server";
            default -> null;
        };
    }

    /**
     * Logs the fingerprint of the certificate of a server that is not verified, so that it can be pinned.
     */
    private static void logPeerFingerprint(ServerConfig serverConfig, SSLSocket socket) {
        try {
            java.security.cert.Certificate[] certs = socket.getSession().getPeerCertificates();
            if (certs.length > 0 && certs[0] instanceof java.security.cert.X509Certificate x509) {
                String key = serverConfig.getIndex() > 0 ? "server." + serverConfig.getIndex() : "server.N";
                logger.info("{} presented a certificate that is not verified, to accept only this one set {}.ssl.fingerprint={}",
                        serverConfig.describe(), key, PinnedCertificateTrustManager.fingerprint(x509));
            }
        } catch (Exception e) {
            logger.debug("Unable to read the certificate of {}", serverConfig.describe(), e);
        }
    }

    /**
     * A single connection attempt to the next server in the list.
     *
     * @return CONNECTED on success, otherwise why the attempt failed so that {@link #connect()} retries
     */
    private ConnectOutcome connectOnce() throws IOException, IrcException, NickAlreadyInUseException {

        ServerConfig serverConfig = _config.getServer();
        _server = serverConfig.getHostName();
        _port = serverConfig.getPort();
        _password = serverConfig.getPassword();
        _inputThread = null;
        _outputThread = null;

        if (isConnected()) {
            throw new IOException("The Bot is already connected to an IRC server. Disconnect first.");
        }

        // Clear everything we may have know about channels.
        this.removeAllChannels();

        // Never without TLS unless allowed, and never another mechanism than the configured one.
        boolean useSasl = serverConfig.isSaslEnabled();
        SaslMechanism mechanism = serverConfig.getSaslMechanism();
        String refusal = serverConfig.getSaslRefusal();
        X509ExtendedKeyManager clientKey = null;
        if (_withoutClientCert.remove(serverConfig)) {
            useSasl = false;
        }
        if (useSasl && refusal == null && mechanism == SaslMechanism.EXTERNAL) {
            try {
                clientKey = serverConfig.loadClientCert();
            } catch (TlsConfigException | InvalidPathException e) {
                refusal = "ssl.client_cert cannot be used: " + e.getMessage();
            }
        }
        if (refusal != null) {
            useSasl = false;
            if (serverConfig.isSaslRequired()) {
                logger.error("SASL is configured for {}:{} but {}. sasl.required=true, skipping this server",
                        _server, _port, refusal);
                return ConnectOutcome.SASL_FAILED;
            }
            logger.error("SASL is configured for {}:{} but {}. Connecting without SASL", _server, _port, refusal);
        }
        SocketFactory factory = serverConfig.getSocketFactory(clientKey);

        String bindAddress = _config.getLocalBindHost();
        boolean clientCertRefused = false;
        Socket socket;
        try {
            // Connect to the server.
            if (factory == null) {
                factory = SocketFactory.getDefault();
            }
            logger.debug("Connecting to [{}:{}]", _server, _port);
            if (bindAddress == null || bindAddress.equals("")) {
                socket = factory.createSocket(_server, _port);
            } else {
                socket = factory.createSocket(_server, _port, InetAddress.getByName(bindAddress), 0);
            }
            if (serverConfig.isSsl()) {
                String[] cipherSuites = GlobalContext.getConfig().getCipherSuites();
                if (cipherSuites != null) {
                    ((SSLSocket) socket).setEnabledCipherSuites(cipherSuites);
                }
                String[] sslProtocols = GlobalContext.getConfig().getSSLProtocols();
                if (sslProtocols != null) {
                    ((SSLSocket) socket).setEnabledProtocols(sslProtocols);
                }
                logger.debug("[{}] Enabled ciphers for this new connection are as follows: '{}'",
                        ((SSLSocket) socket).getRemoteSocketAddress(),
                        Arrays.toString(((SSLSocket) socket).getEnabledCipherSuites()));
                logger.debug("[{}] Enabled protocols for this new connection are as follows: '{}'",
                        ((SSLSocket) socket).getRemoteSocketAddress(),
                        Arrays.toString(((SSLSocket) socket).getEnabledProtocols()));
                ((SSLSocket) socket).setUseClientMode(true);
                ServerConfig.TlsTrust trust = serverConfig.getTlsTrust();
                if (trust == ServerConfig.TlsTrust.VERIFIED) {
                    // set by the socket factory, never send a password without it
                    if (!"HTTPS".equals(((SSLSocket) socket).getSSLParameters().getEndpointIdentificationAlgorithm())) {
                        socket.close();
                        throw new IOException("TLS host name verification is not enabled on the socket, refusing to connect");
                    }
                } else if (trust == ServerConfig.TlsTrust.UNVERIFIED && useSasl) {
                    logger.warn("sasl.allow_insecure_tls=true for {}: the server certificate is not verified,"
                            + " a man in the middle could {}", serverConfig.describe(),
                            mechanism == SaslMechanism.PLAIN ? "capture the SASL password"
                                    : mechanism.isScram() ? "impersonate the server and guess the SASL password offline"
                                    : "impersonate the server");
                }
                try {
                    ((SSLSocket) socket).startHandshake();
                } catch (IOException e) {
                    // With TLS 1.2 the server refuses the client certificate here, with TLS 1.3 usually later
                    clientCertRefused = clientKey != null && !isServerCertificateFailure(e);
                    String reason = tlsFailureHint(serverConfig, trust);
                    if (reason != null && !clientCertRefused && e instanceof SSLException) {
                        logger.error("TLS certificate verification of {} failed: {}. {}",
                                serverConfig.describe(), e.getMessage(), reason);
                    }
                    socket.close();
                    throw e;
                }
                if (trust == ServerConfig.TlsTrust.UNVERIFIED) {
                    logPeerFingerprint(serverConfig, (SSLSocket) socket);
                }
            }
            logger.info("*** Connected to server [{}:{}]", _server, _port);
        } catch (IOException e) {
            // Something failed during connecting, connect() retries with another server
            if (clientCertRefused) {
                String reason = "the TLS handshake failed, the server may not accept the client certificate: "
                        + e.getMessage();
                if (serverConfig.isSaslRequired()) {
                    logger.error("SASL EXTERNAL failed on {} ({}); sasl.required=true, not connecting without it",
                            serverConfig.describe(), reason);
                } else {
                    skipClientCert(serverConfig, reason);
                }
                return ConnectOutcome.CONNECTION_FAILED;
            }
            logger.warn("Connection to {}:{} failed with error {}, retrying or trying next server if one is available",
                    _server, _port, e.getMessage());
            return ConnectOutcome.CONNECTION_FAILED;
        }

        _inetAddress = socket.getLocalAddress();

        InputStreamReader inputStreamReader = new InputStreamReader(socket.getInputStream(), getEncoding());
        OutputStreamWriter outputStreamWriter = new OutputStreamWriter(socket.getOutputStream(), getEncoding());

        BufferedReader breader = new BufferedReader(inputStreamReader);
        BufferedWriter bwriter = new BufferedWriter(outputStreamWriter);

        // Attempt to join the server.
        if (_password != null && !_password.equals("")) {
            OutputThread.sendRawLine(this, bwriter, "PASS " + _password);
        }
        // IRCv3 capability negotiation and SASL, only when configured for this server.
        // CAP LS goes after PASS and before NICK/USER so the server holds registration until CAP END.
        SaslNegotiator sasl = null;
        if (useSasl) {
            sasl = new SaslNegotiator(mechanism, serverConfig.getSaslUsername(), serverConfig.getSaslPassword(),
                    serverConfig.isSaslRequired(), SaslNegotiator.DEFAULT_TIMEOUT_MILLIS);
            sendRawLines(bwriter, sasl.start(System.currentTimeMillis()));
        }
        String nick = _config.getNick();
        OutputThread.sendRawLine(this, bwriter, "NICK " + nick);
        this.setNick(nick);
        OutputThread.sendRawLine(this, bwriter, "USER " + _config.getUser() + " 8 * :" + _config.getName());

        _inputThread = new InputThread(this, socket, breader, bwriter);

        // During our connect phase we might receive commands we cannot process yet, so
        // we store them for later processing
        // Certain commands expect our _hostMask to be filled with correct data for
        // example
        List<String> storedCommands = new ArrayList<>();

        // Read stuff back from the server to see if we connected.
        String line;
        int tries = 1;
        int maxNickLength = 0; // unknown until the server truncates a nick
        boolean registered = false; // set when the server completed registration (004)
        while ((line = readRegistrationLine(socket, breader, bwriter, sasl)) != null) {

            // Quickly process PING requests otherwise we might be kicked offline during our
            // connecting phase
            if (line.startsWith("PING ")) {
                this.onServerPing(line.substring(5));
                continue;
            }
            if (sasl != null) {
                boolean consumed = false;
                if (!line.isEmpty()) {
                    SaslNegotiator.Result result = sasl.handleLine(line, System.currentTimeMillis());
                    if (result.isConsumed()) {
                        logger.debug("[RAW INPUT]: {}", SaslNegotiator.maskForLog(line));
                        consumed = true;
                    }
                    sendRawLines(bwriter, result.getLinesToSend());
                }
                if (sasl.isAborted() && clientKey != null && !serverConfig.isSaslRequired()) {
                    // no login without SASL on this connection, it is gone
                    skipClientCert(serverConfig, sasl.getFailureReason());
                    socket.close();
                    _inputThread = null;
                    return ConnectOutcome.CONNECTION_FAILED;
                }
                if (sasl.isAborted()) {
                    // SASL did not succeed and is required, or the connection is lost: try the next server
                    logger.warn("SASL {} on {}:{} ({}), retrying or trying next server if one is available",
                            serverConfig.isSaslRequired() ? "required but failed" : "failed", _server, _port, sasl.getFailureReason());
                    OutputThread.sendRawLine(this, bwriter, "QUIT :SASL authentication failed");
                    socket.close();
                    _inputThread = null;
                    return ConnectOutcome.SASL_FAILED;
                }
                if (consumed || line.isEmpty()) {
                    continue;
                }
            }
            storedCommands.add(line);

            int firstSpace = line.indexOf(" ");
            int secondSpace = line.indexOf(" ", firstSpace + 1);
            if (secondSpace >= 0) {
                String code = line.substring(firstSpace + 1, secondSpace);

                if (code.equals("001")) {
                    int thirdSpace = line.indexOf(" ", secondSpace + 1);
                    if (thirdSpace >= 0) {
                        nick = line.substring(secondSpace + 1, thirdSpace);
                        this.setNick(nick);
                    }
                } else if (code.equals("004")) {
                    // We're connected to the server.
                    registered = true;
                    break;
                } else if (code.equals("433")) {
                    if (_config.getAutoNick() && tries < MAX_AUTONICK_TRIES) {
                        // The server echoes the nick it tried. If that is shorter than what we sent,
                        // it truncated our nick to its NICKLEN, and so would truncate "nick + tries"
                        // back to the same taken nick forever. Learn the limit and fit the retry in it.
                        String triedNick = getNickFromNickInUse(line);
                        if (triedNick != null && triedNick.length() < nick.length()) {
                            maxNickLength = triedNick.length();
                        }
                        tries++;
                        nick = getAutoNick(_config.getNick(), tries, maxNickLength);
                        OutputThread.sendRawLine(this, bwriter, "NICK " + nick);
                        this.setNick(nick);
                    } else {
                        socket.close();
                        _inputThread = null;
                        throw new NickAlreadyInUseException(line);
                    }
                } else if (code.equals("439")) {
                    // seems to be sent from some servers to trick fake clients into disconnecting
                    logger.info(
                            "Received response code 439 from server.  Ignoring as this shouldn't mean anything as it is sometimes used to trap bots and spammers.");
                } else if (code.startsWith("5") || code.startsWith("4")) {
                    socket.close();
                    _inputThread = null;
                    throw new IrcException("Could not log into the IRC server: " + line);
                }
            }
        }

        if (!registered) {
            // readLine() returned null: the server closed the connection before completing registration
            return connectionClosedDuringLogin(socket, "before registration completed");
        }

        if (sasl != null && sasl.isAuthenticated()) {
            // reset the SASL backoff
            _saslFailures = 0;
        }

        // Find what the server considers our hostmask to be
        OutputThread.sendRawLine(this, bwriter, "WHOIS " + nick);
        String hostMask = "";
        boolean whoisDone = false;
        while ((line = readLoginLine(breader)) != null) {

            // Quickly process PING requests otherwise we might be kicked offline during our
            // connecting phase
            if (line.startsWith("PING ")) {
                this.onServerPing(line.substring(5));
                continue;
            }

            // Store the commands to handle later
            storedCommands.add(line);

            StringTokenizer tokenizer = new StringTokenizer(line);
            // Disregard sender
            tokenizer.nextToken();
            String code = tokenizer.nextToken();
            if (code.equals("311")) {
                // Whois reply received
                // Disregard target
                tokenizer.nextToken();
                String ourNick = tokenizer.nextToken();
                String ourUser = tokenizer.nextToken();
                String ourHost = tokenizer.nextToken();
                hostMask = ourNick + "!" + ourUser + "@" + ourHost;
                whoisDone = true;
                break;
            } else if (code.equals("318")) {
                // End of whois reached.
                whoisDone = true;
                break;
            } else if (code.startsWith("4") || code.startsWith("5")) {
                // Error returned from command
                logger.error("Error returned from whois command: {}", line);
                whoisDone = true;
                break;
            }
        }
        if (!whoisDone) {
            return connectionClosedDuringLogin(socket, "while waiting for the WHOIS reply");
        }
        this.setHostMask(hostMask);

        logger.info("*** Logged onto server.");

        // This makes the socket timeout on read operations after 5 minutes.
        // Maybe in some future version I will let the user change this at runtime.
        socket.setSoTimeout(5 * 60 * 1000);

        // Process all stored messages
        for (String storedLine : storedCommands) {
            handleLine(storedLine);
        }

        // Now start the InputThread to read all other lines from the server.
        _inputThread.start();

        // Now start the outputThread that will be used to send all messages.
        if (_outputThread == null) {
            _outputThread = new OutputThread(this, _outQueue);
            _outputThread.start();
        }

        this.onConnect();
        return ConnectOutcome.CONNECTED;
    }

    /**
     * The server closed the connection (EOF) during login: clean up and report a connection failure
     * so that {@link #connect()} retries, instead of going on as if we were logged on.
     */
    private ConnectOutcome connectionClosedDuringLogin(Socket socket, String when) {
        logger.warn("Connection to {}:{} was closed by the server {}, retrying or trying next server if one is available",
                _server, _port, when);
        try {
            socket.close();
        } catch (IOException e) {
            // already closing, nothing to do
        }
        _inputThread = null;
        return ConnectOutcome.CONNECTION_FAILED;
    }

    /**
     * Remembers that a server with sasl.required=false did not accept the client certificate, so that the next
     * attempt on it registers without SASL instead of failing for ever.
     */
    private void skipClientCert(ServerConfig serverConfig, String reason) {
        logger.warn("SASL EXTERNAL failed on {} ({}). Connecting without SASL and without the client certificate on the"
                + " next attempt", serverConfig.describe(), reason);
        _withoutClientCert.add(serverConfig);
    }

    /**
     * @return true when a TLS handshake failed because we did not accept the certificate of the server
     */
    private static boolean isServerCertificateFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.security.cert.CertificateException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reads one line during registration. While a SASL negotiation is pending the read is bounded
     * by the negotiation timeout; when it expires the negotiator falls back (CAP END) or aborts
     * and an empty line is returned so the caller can check the negotiator state. The same goes for a connection
     * that ends meanwhile.
     */
    private String readRegistrationLine(Socket socket, BufferedReader breader, BufferedWriter bwriter,
                                        SaslNegotiator sasl) throws IOException {
        if (sasl == null) {
            return readLoginLine(breader);
        }
        if (!sasl.isPending()) {
            socket.setSoTimeout(0);
            return readLoginLine(breader);
        }
        long now = System.currentTimeMillis();
        socket.setSoTimeout((int) Math.max(1L, Math.min(Integer.MAX_VALUE, sasl.millisUntilTimeout(now))));
        try {
            String line = breader.readLine();
            if (line == null) {
                sasl.abortOnConnectionLost("closed by the server");
                return "";
            }
            return line;
        } catch (SocketTimeoutException e) {
            sendRawLines(bwriter, sasl.checkTimeout(System.currentTimeMillis()));
            return "";
        } catch (IOException e) {
            // With TLS 1.3 a server that refuses the client certificate only says so after the handshake
            sasl.abortOnConnectionLost(e.getMessage());
            return "";
        }
    }

    /**
     * @return the next line, or null when the connection ended, whether it was closed or broken: an exception would
     * stop the bot instead of trying again
     */
    private static String readLoginLine(BufferedReader breader) {
        try {
            return breader.readLine();
        } catch (IOException e) {
            logger.warn("Connection lost during login: {}", e.getMessage());
            return null;
        }
    }

    private void sendRawLines(BufferedWriter bwriter, List<String> lines) {
        for (String l : lines) {
            OutputThread.sendRawLine(this, bwriter, l);
        }
    }

    /**
     * Reconnects to the IRC server that we were previously connected to.
     * If necessary, the appropriate port number and password will be used.
     * This method will throw an IrcException if we have never connected
     * to an IRC server previously.
     *
     * @throws IOException               if it was not possible to connect to the
     *                                   server.
     * @throws IrcException              if the server would not let us join it.
     * @throws NickAlreadyInUseException if our nick is already in use on the
     *                                   server.
     * @since PircBot 0.9.9
     */
    public final synchronized void reconnect() throws IOException, IrcException, NickAlreadyInUseException {
        if (getServer() == null) {
            throw new IrcException(
                    "Cannot reconnect to an IRC server because we were never connected to one previously!");
        }
        if (!_userDisconnected) {
            try {
                wait(_config.getConnectDelay());
            } catch (InterruptedException e) {
                // do nothing
            }
        }
        connect();
    }

    /**
     * This method disconnects from the server cleanly by calling the
     * quitServer() method. Providing the PircBot was connected to an
     * IRC server, the onDisconnect() will be called as soon as the
     * disconnection is made by the server.
     *
     * @see #quitServer() quitServer
     * @see #quitServer(String) quitServer
     */
    public final synchronized void disconnect() {
        this.quitServer();
    }

    private void joinChannel(ChannelConfig chan) {
        String chanName = chan.getName();
        String chanKey = chan.getChanKey();
        if (chanKey != null && !chanKey.equals("")) {
            this.sendRawLine("JOIN " + chanName + " " + chanKey);
        } else {
            this.sendRawLine("JOIN " + chanName);
        }
    }

    private void sendtoListener(String channel, String sender, String hostname, String message) {
        for (ListenerInterface listener : new ArrayList<>(_listeners)) {
            listener.handleInput(this.getBotName(), channel, sender, hostname, message);
        }
    }

    /**
     * Parts a channel.
     *
     * @param channel The name of the channel to leave.
     */
    public final void partChannel(String channel) {
        this.sendRawLine("PART " + channel);
    }

    /**
     * Parts a channel, giving a reason.
     *
     * @param channel The name of the channel to leave.
     * @param reason  The reason for parting the channel.
     */
    public final void partChannel(String channel, String reason) {
        this.sendRawLine("PART " + channel + " :" + reason);
    }

    /**
     * Quits from the IRC server.
     * Providing we are actually connected to an IRC server, the
     * onDisconnect() method will be called as soon as the IRC server
     * disconnects us.
     */
    public final void quitServer() {
        this.quitServer("");
    }

    /**
     * Quits from the IRC server with a reason.
     * Providing we are actually connected to an IRC server, the
     * onDisconnect() method will be called as soon as the IRC server
     * disconnects us.
     *
     * @param reason The reason for quitting the server.
     */
    public final void quitServer(String reason) {
        this.sendRawLine("QUIT :" + reason);
        // sendRawLine forces a flush on the output stream so we can empty the queue now
        this.emptyOutgoingQueue();
    }

    /**
     * Sends a raw line to the IRC server as soon as possible, bypassing the
     * outgoing message queue.
     *
     * @param line The raw line to send to the IRC server.
     */
    public final synchronized void sendRawLine(String line) {
        if (isConnected()) {
            _inputThread.sendRawLine(line);
        }
    }

    /**
     * Sends a raw line through the outgoing message queue.
     *
     * @param line The raw line to send to the IRC server.
     */
    public final synchronized void sendRawLineViaQueue(String line) {
        if (line == null) {
            throw new NullPointerException("Cannot send null messages to server");
        }
        if (isConnected()) {
            _outQueue.add(line);
        }
    }

    public final synchronized void emptyOutgoingQueue() {
        _outQueue.clear();
    }

    /**
     * Sends a message to a channel or a private message to a user. These
     * messages are added to the outgoing message queue and sent at the
     * earliest possible opportunity.
     * <p>
     * Some examples: -
     * 
     * <pre>
     * // Send the message "Hello!" to the channel #cs.
     * sendMessage("#cs", "Hello!");
     *
     * // Send a private message to Paul that says "Hi".
     * sendMessage("Paul", "Hi");
     * </pre>
     * <p>
     * You may optionally apply colours, boldness, underlining, etc to
     * the message by using the {@code Colors} class.
     *
     * @param target  The name of the channel or user nick to send to.
     * @param message The message to send.
     */
    public final void sendMessage(String target, String message) {
        _outQueue.add("PRIVMSG " + target + " :" + message);
    }

    /**
     * Sends an action to the channel or to a user.
     *
     * @param target The name of the channel or user nick to send to.
     * @param action The action to send.
     */
    public final void sendAction(String target, String action) {
        sendCTCPCommand(target, "ACTION " + action);
    }

    /**
     * Sends a notice to the channel or to a user.
     *
     * @param target The name of the channel or user nick to send to.
     * @param notice The notice to send.
     */
    public final void sendNotice(String target, String notice) {
        _outQueue.add("NOTICE " + target + " :" + notice);
    }

    /**
     * Sends a CTCP command to a channel or user. (Client to client protocol).
     * Examples of such commands are "PING <number>", "FINGER", "VERSION", etc.
     * For example, if you wish to request the version of a user called "Dave",
     * then you would call {@code sendCTCPCommand("Dave", "VERSION");}.
     * The type of response to such commands is largely dependant on the target
     * client software.
     *
     * @param target  The name of the channel or user to send the CTCP message to.
     * @param command The CTCP command to send.
     * @since PircBot 0.9.5
     */
    public final void sendCTCPCommand(String target, String command) {
        _outQueue.add("PRIVMSG " + target + " :\u0001" + command + "\u0001");
    }

    /**
     * Attempt to change the current nick (nickname) of the bot when it
     * is connected to an IRC server.
     * After confirmation of a successful nick change, the getNick method
     * will return the new nick.
     *
     * @param newNick The new nick to use.
     */
    public final void changeNick(String newNick) {
        this.sendRawLine("NICK " + newNick);
    }

    /**
     * Set the mode of a channel.
     * This method attempts to set the mode of a channel. This
     * may require the bot to have operator status on the channel.
     * For example, if the bot has operator status, we can grant
     * operator status to "Dave" on the #cs channel
     * by calling setMode("#cs", "+o Dave");
     * An alternative way of doing this would be to use the op method.
     *
     * @param channel The channel on which to perform the mode change.
     * @param mode    The new mode to apply to the channel. This may include
     *                zero or more arguments if necessary.
     * @see #op(String, String) op
     */
    public final void setMode(String channel, String mode) {
        this.sendRawLine("MODE " + channel + " " + mode);
    }

    /**
     * Sends an invitation to join a channel. Some channels can be marked
     * as "invite-only", so it may be useful to allow a bot to invite people
     * into it.
     *
     * @param nick    The nick of the user to invite
     * @param channel The channel you are inviting the user to join.
     */
    public final void sendInvite(String nick, String channel) {
        this.sendRawLine("INVITE " + nick + " :" + channel);
    }

    /**
     * Bans a user from a channel. An example of a valid hostmask is
     * "*!*compu@*.18hp.net". This may be used in conjunction with the
     * kick method to permanently remove a user from a channel.
     * Successful use of this method may require the bot to have operator
     * status itself.
     *
     * @param channel  The channel to ban the user from.
     * @param hostmask A hostmask representing the user we're banning.
     */
    public final void ban(String channel, String hostmask) {
        this.sendRawLine("MODE " + channel + " +b " + hostmask);
    }

    /**
     * Unbans a user from a channel. An example of a valid hostmask is
     * "*!*compu@*.18hp.net".
     * Successful use of this method may require the bot to have operator
     * status itself.
     *
     * @param channel  The channel to unban the user from.
     * @param hostmask A hostmask representing the user we're unbanning.
     */
    public final void unBan(String channel, String hostmask) {
        this.sendRawLine("MODE " + channel + " -b " + hostmask);
    }

    /**
     * Grants operator privilidges to a user on a channel.
     * Successful use of this method may require the bot to have operator
     * status itself.
     *
     * @param channel The channel we're opping the user on.
     * @param nick    The nick of the user we are opping.
     */
    public final void op(String channel, String nick) {
        this.setMode(channel, "+o " + nick);
    }

    /**
     * Removes operator privilidges from a user on a channel.
     * Successful use of this method may require the bot to have operator
     * status itself.
     *
     * @param channel The channel we're deopping the user on.
     * @param nick    The nick of the user we are deopping.
     */
    public final void deOp(String channel, String nick) {
        this.setMode(channel, "-o " + nick);
    }

    /**
     * Grants voice privilidges to a user on a channel.
     * Successful use of this method may require the bot to have operator
     * status itself.
     *
     * @param channel The channel we're voicing the user on.
     * @param nick    The nick of the user we are voicing.
     */
    public final void voice(String channel, String nick) {
        this.setMode(channel, "+v " + nick);
    }

    /**
     * Removes voice privilidges from a user on a channel.
     * Successful use of this method may require the bot to have operator
     * status itself.
     *
     * @param channel The channel we're devoicing the user on.
     * @param nick    The nick of the user we are devoicing.
     */
    public final void deVoice(String channel, String nick) {
        this.setMode(channel, "-v " + nick);
    }

    /**
     * Set the topic for a channel.
     * This method attempts to set the topic of a channel. This
     * may require the bot to have operator status if the topic
     * is protected.
     *
     * @param channel The channel on which to perform the mode change.
     * @param topic   The new topic for the channel.
     */
    public final void setTopic(String channel, String topic) {
        this.sendRawLine("TOPIC " + channel + " :" + topic);
    }

    /**
     * Kicks a user from a channel.
     * This method attempts to kick a user from a channel and
     * may require the bot to have operator status in the channel.
     *
     * @param channel The channel to kick the user from.
     * @param nick    The nick of the user to kick.
     */
    public final void kick(String channel, String nick) {
        this.kick(channel, nick, "");
    }

    /**
     * Kicks a user from a channel, giving a reason.
     * This method attempts to kick a user from a channel and
     * may require the bot to have operator status in the channel.
     *
     * @param channel The channel to kick the user from.
     * @param nick    The nick of the user to kick.
     * @param reason  A description of the reason for kicking a user.
     */
    public final void kick(String channel, String nick, String reason) {
        this.sendRawLine("KICK " + channel + " " + nick + " :" + reason);
    }

    /**
     * Issues a request for a list of all channels on the IRC server.
     * When the PircBot receives information for each channel, it will
     * call the onChannelInfo method, which you will need to override
     * if you want it to do anything useful.
     *
     * @see #onChannelInfo(String, int, String) onChannelInfo
     */
    public final void listChannels() {
        this.listChannels(null);
    }

    /**
     * Issues a request for a list of all channels on the IRC server.
     * When the PircBot receives information for each channel, it will
     * call the onChannelInfo method, which you will need to override
     * if you want it to do anything useful.
     * <p>
     * Some IRC servers support certain parameters for LIST requests.
     * One example is a parameter of ">10" to list only those channels
     * that have more than 10 users in them. Whether these parameters
     * are supported or not will depend on the IRC server software.
     *
     * @param parameters The parameters to supply when requesting the
     *                   list.
     * @see #onChannelInfo(String, int, String) onChannelInfo
     */
    public final void listChannels(String parameters) {
        if (parameters == null) {
            this.sendRawLine("LIST");
        } else {
            this.sendRawLine("LIST " + parameters);
        }
    }

    /**
     * This method handles events when any line of text arrives from the server,
     * then calling the appropriate method in the PircBot. This method is
     * protected and only called by the InputThread for this instance.
     * <p>
     * This method may not be overridden!
     *
     * @param line The raw line of text from the server.
     */
    protected void handleLine(String line) {
        // an empty line from a (non-standard) server causes a failure later on, so skip
        // it
        if (line.length() == 0) {
            return;
        }
        if (logger.isDebugEnabled()) {
            logger.debug("[RAW INPUT]: {}", maskCommandForLog(SaslNegotiator.maskForLog(line)));
        }

        // Check for server pings.
        if (line.startsWith("PING ")) {
            // Respond to the ping and return immediately.
            this.onServerPing(line.substring(5));
            return;
        }

        String sourceNick = "";
        String sourceLogin = "";
        String sourceHostname = "";

        StringTokenizer tokenizer = new StringTokenizer(line);
        String senderInfo = tokenizer.nextToken();
        String command = tokenizer.nextToken();
        String target;

        int exclamation = senderInfo.indexOf("!");
        int at = senderInfo.indexOf("@");
        if (senderInfo.startsWith(":")) {
            if (exclamation > 0 && at > 0 && exclamation < at) {
                sourceNick = senderInfo.substring(1, exclamation);
                sourceLogin = senderInfo.substring(exclamation + 1, at);
                sourceHostname = senderInfo.substring(at + 1);
            } else {

                if (tokenizer.hasMoreTokens()) {
                    String token = command;

                    int code = -1;
                    try {
                        code = Integer.parseInt(token);
                    } catch (NumberFormatException e) {
                        // Keep the existing value.
                        // In case of a server PRIVMSG we sould keep the senderInfo as source nick.
                        sourceNick = senderInfo;
                    }

                    if (code != -1) {
                        String errorStr = token;
                        String response = line.substring(line.indexOf(errorStr, senderInfo.length()) + 4);
                        this.processServerResponse(code, response);
                        // Return from the method.
                        return;
                    }
                } else {
                    // We don't know what this line means.
                    this.onUnknown(line);
                    // Return from the method;
                    return;
                }

            }
        }

        command = command.toUpperCase();
        if (sourceNick.startsWith(":")) {
            sourceNick = sourceNick.substring(1);
        }
        target = tokenizer.nextToken();

        if (target.startsWith(":")) {
            target = target.substring(1);
        }

        // Check for CTCP requests.
        if (command.equals("PRIVMSG") && line.indexOf(":\u0001") > 0 && line.endsWith("\u0001")) {
            String request = line.substring(line.indexOf(":\u0001") + 2, line.length() - 1);
            if (request.equals("VERSION")) {
                // VERSION request
                this.onVersion(sourceNick, sourceLogin, sourceHostname, target);
            } else if (request.startsWith("ACTION ")) {
                // ACTION request
                this.onAction(sourceNick, sourceLogin, sourceHostname, target, request.substring(7));
            } else if (request.startsWith("PING ")) {
                // PING request
                this.onPing(sourceNick, sourceLogin, sourceHostname, target, request.substring(5));
            } else if (request.equals("TIME")) {
                // TIME request
                this.onTime(sourceNick, sourceLogin, sourceHostname, target);
            } else if (request.equals("FINGER")) {
                // FINGER request
                this.onFinger(sourceNick, sourceLogin, sourceHostname, target);
            } else {
                // An unknown CTCP message - ignore it.
                this.onUnknown(line);
            }
        } else if (command.equals("PRIVMSG") && _channelPrefixes.indexOf(target.charAt(0)) >= 0) {
            // This is a normal message to a channel.
            this.onMessage(target, sourceNick, sourceLogin, sourceHostname, line.substring(line.indexOf(" :") + 2));
        } else if (command.equals("PRIVMSG")) {
            // This is a private message to us.
            this.onPrivateMessage(sourceNick, sourceLogin, sourceHostname, line.substring(line.indexOf(" :") + 2));
        } else if (command.equals("JOIN")) {
            // Someone is joining a channel.
            // target = channel name
            this.addUser(target, new IrcUser("", sourceNick));
            this.onJoin(target, sourceNick, sourceLogin, sourceHostname);
        } else if (command.equals("PART")) {
            // Someone is parting from a channel.
            this.removeUser(target, sourceNick);
            if (sourceNick.equals(this.getNick())) {
                this.removeChannel(target);
            }
            this.onPart(target, sourceNick, sourceLogin, sourceHostname);
        } else if (command.equals("NICK")) {
            // Somebody is changing their nick.
            // target = new nick name
            this.renameUser(sourceNick, target);
            if (sourceNick.equals(this.getNick())) {
                // Update our nick if it was us that changed nick.
                this.setNick(target);
            }
            this.onNickChange(sourceNick, sourceLogin, sourceHostname, target);
        } else if (command.equals("NOTICE")) {
            // Someone is sending a notice.
            this.onNotice(sourceNick, sourceLogin, sourceHostname, target, line.substring(line.indexOf(" :") + 2));
        } else if (command.equals("QUIT")) {
            // Someone has quit from the IRC server.
            if (sourceNick.equals(this.getNick())) {
                this.removeAllChannels();
            } else {
                this.removeUser(sourceNick);
            }
            this.onQuit(sourceNick, sourceLogin, sourceHostname, line.substring(line.indexOf(" :") + 2));
        } else if (command.equals("KICK")) {
            // Somebody has been kicked from a channel.
            String recipient = tokenizer.nextToken();
            if (recipient.equals(this.getNick())) {
                this.removeChannel(target);
            }
            this.removeUser(target, recipient);
            this.onKick(target, sourceNick, sourceLogin, sourceHostname, recipient,
                    line.substring(line.indexOf(" :") + 2));
        } else if (command.equals("MODE")) {
            // Somebody is changing the mode on a channel or user.
            String mode = line.substring(line.indexOf(target, 2) + target.length() + 1);
            if (mode.startsWith(":")) {
                mode = mode.substring(1);
            }
            this.processMode(target, sourceNick, sourceLogin, sourceHostname, mode);
        } else if (command.equals("TOPIC")) {
            // Someone is changing the topic.
            this.onTopic(target, line.substring(line.indexOf(" :") + 2), sourceNick, System.currentTimeMillis(), true);
        } else if (command.equals("INVITE")) {
            // Somebody is inviting somebody else into a channel.
            this.onInvite(target, sourceNick, sourceLogin, sourceHostname, line.substring(line.indexOf(" :") + 2));
        } else {
            // If we reach this point, then we've found something that the PircBot
            // Doesn't currently deal with.
            this.onUnknown(line);
        }
    }

    /**
     * This method is called once the PircBot has successfully connected to
     * the IRC server.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @since PircBot 0.9.6
     */
    protected void onConnect() {
        // Do any commands requested on connect
        for (String command : _config.getConnectCommands()) {
            sendRawLine(command);
        }

        // Check if nickserv is wanted
        if (_config.getNickservEnabled()) {
            doNickservCommands();
        }

        // Set any user mode changes asked for
        if (_config.getUserModes() != null) {
            sendRawLine("MODE " + getNick() + " " + _config.getUserModes());
        }

        slowDown();

        // Check if chanserv is wanted
        if (_config.getChanservEnabled()) {
            doChanservInvites();
        }

        // Join channels
        joinChannels();
    }

    private void slowDown() {
        if (_config.getDelayAfterNickserv() > 0) {
            try {
                logger.debug("Delaying for '{}' milliseconds, Started", _config.getDelayAfterNickserv());
                Thread.sleep(_config.getDelayAfterNickserv());
            } catch (InterruptedException ignored) {
            }
            logger.debug("Delaying for '{}' milliseconds, Completed", _config.getDelayAfterNickserv());
        }
    }

    private void joinChannels() {
        for (ChannelConfig chan : _config.getChannels()) {
            if (!hasUsableBlowfishSettings(chan)) {
                leaveRefusedChannel(chan);
                continue;
            }
            BlowfishManager cipher = null;
            if (_config.getBlowfishEnabled()) {
                cipher = new BlowfishManager(chan.getBlowKey(), chan.getBlowMode(), _config.getBlowfishEcbFallback());
                _ciphers.put(chan.getName(), cipher);
            }
            _writers.put(chan.getName(), new OutputWriter(this, chan.getName(), cipher));
            // Check whether we are in the channel, if not then join
            if (!_channels.containsKey(chan.getName())) {
                joinChannel(chan);
            }
        }
    }

    /**
     * @return false if blowfish is enabled and the channel has no key or an unknown mode, which is logged.
     * The bot must not use such a channel, it would send less protected text than the admin expects
     */
    private boolean hasUsableBlowfishSettings(ChannelConfig chan) {
        if (!_config.getBlowfishEnabled()) {
            return true;
        }
        if (chan.getBlowKey() == null || chan.getBlowKey().isEmpty()) {
            logger.error("Blowfish is enabled but no blowkey is set for channel {}, the bot will not join this channel",
                    chan.getName());
            return false;
        }
        if (!BlowfishManager.isKnownMode(chan.getBlowMode())) {
            logger.error("Unknown blowmode [{}] for channel {}, use cbc or ecb, the bot will not join this channel",
                    chan.getBlowMode(), chan.getName());
            return false;
        }
        return true;
    }

    /**
     * On a reload the bot may already be in a channel whose new settings are refused: stop using
     * the old key and leave, otherwise the announces would go on with the old settings.
     */
    private void leaveRefusedChannel(ChannelConfig chan) {
        // These maps only lower case the key in get/put/containsKey
        _ciphers.remove(chan.getName().toLowerCase());
        _writers.remove(chan.getName().toLowerCase());
        if (_channels.containsKey(chan.getName())) {
            partChannel(chan.getName(), "No longer servicing this channel");
        }
    }

    /**
     * This method carries out the actions to be performed when the PircBot
     * gets disconnected. This may happen if the PircBot quits from the
     * server, or if the connection is unexpectedly lost.
     * <p>
     * Disconnection from the IRC server is detected immediately if either
     * we or the server close the connection normally. If the connection to
     * the server is lost, but neither we nor the server have explicitly closed
     * the connection, then it may take a few minutes to detect (this is
     * commonly referred to as a "ping timeout").
     * <p>
     * If you wish to get your IRC bot to automatically rejoin a server after
     * the connection has been lost, then this is probably the ideal method to
     * override to implement such functionality.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     */
    protected void onDisconnect() {
        if (_outputThread != null) {
            _outputThread.interrupt();
        }
        try {
            if (!_isTerminated && !_userDisconnected) {
                keepConnecting(true);
            }
        } catch (Exception e) {
            logger.warn("Error connecting to server", e);
        }
    }

    /**
     * This method is called by the PircBot when a numeric response
     * is received from the IRC server. We use this method to
     * allow PircBot to process various responses from the server
     * before then passing them on to the onServerResponse method.
     * <p>
     * Note that this method is private and should not appear in any
     * of the javadoc generated documenation.
     *
     * @param code     The three-digit numerical code for the response.
     * @param response The full response from the IRC server.
     */
    private void processServerResponse(int code, String response) {

        if (code == RPL_LIST) {
            // This is a bit of information about a channel.
            int firstSpace = response.indexOf(' ');
            int secondSpace = response.indexOf(' ', firstSpace + 1);
            int thirdSpace = response.indexOf(' ', secondSpace + 1);
            int colon = response.indexOf(':');
            String channel = response.substring(firstSpace + 1, secondSpace);
            int userCount = 0;
            try {
                userCount = Integer.parseInt(response.substring(secondSpace + 1, thirdSpace));
            } catch (NumberFormatException e) {
                // Stick with the value of zero.
            }
            String topic = response.substring(colon + 1);
            this.onChannelInfo(channel, userCount, topic);
        } else if (code == RPL_TOPIC) {
            // This is topic information about a channel we've just joined.
            int firstSpace = response.indexOf(' ');
            int secondSpace = response.indexOf(' ', firstSpace + 1);
            int colon = response.indexOf(':');
            String channel = response.substring(firstSpace + 1, secondSpace);
            String topic = response.substring(colon + 1);

            _topics.put(channel, topic);
        } else if (code == RPL_TOPICINFO) {
            StringTokenizer tokenizer = new StringTokenizer(response);
            tokenizer.nextToken();
            String channel = tokenizer.nextToken();
            String setBy = tokenizer.nextToken();
            long date = 0;
            try {
                date = Long.parseLong(tokenizer.nextToken()) * 1000;
            } catch (NumberFormatException e) {
                // Stick with the default value of zero.
            }

            String topic = _topics.get(channel);
            _topics.remove(channel);

            this.onTopic(channel, topic, setBy, date, false);
        } else if (code == RPL_NAMREPLY) {
            // This is a list of nicks in a channel that we've just joined.
            int channelEndIndex = response.indexOf(" :");
            String channel = response.substring(response.lastIndexOf(' ', channelEndIndex - 1) + 1, channelEndIndex);

            StringTokenizer tokenizer = new StringTokenizer(response.substring(response.indexOf(" :") + 2));
            while (tokenizer.hasMoreTokens()) {
                String nick = tokenizer.nextToken();
                StringBuilder prefixBuilder = new StringBuilder();
                while (nick.length() > 0) {
                    char first = nick.charAt(0);
                    if (first >= 0x41 && first <= 0x7D) {
                        break;
                    }
                    prefixBuilder.append(first);
                    nick = nick.substring(1);
                }
                this.addUser(channel, new IrcUser(prefixBuilder.toString(), nick));
            }
        } else if (code == RPL_ENDOFNAMES) {
            // This is the end of a NAMES list, so we know that we've got
            // the full list of users in the channel that we just joined.
            String channel = response.substring(response.indexOf(' ') + 1, response.indexOf(" :"));
            IrcUser[] users = this.getUsers(channel);
            this.onUserList(channel, users);
        } else if (code == RPL_HOSTHIDDEN) {
            // Our displayed host changed (for example a cloak set after identifying), the
            // output writers size their lines from our host mask
            String hostMask = hostMaskAfterHostHidden(getHostMask(), response);
            if (hostMask != null) {
                logger.debug("Our host mask is now {}", hostMask);
                setHostMask(hostMask);
            }
        } else if (code == RPL_BOUNCE) {
            int start = response.indexOf("PREFIX") + 7;
            // if this is not found, then the defaults set in the constructor are used
            if (start > 7) {
                // grab from after the equals sign until the next variable
                int end = response.indexOf(" ", start);
                if (end == -1) { // PREFIX could be at the end
                    end = response.length();
                }
                String prefixSegment = response.substring(start, end).trim();
                int firstBracket = prefixSegment.indexOf("(");
                // carry on processing if found, otherwise the defaults set in the constructor
                // will be used
                if (firstBracket != -1) {
                    firstBracket += 1;
                    int secondBracket = prefixSegment.lastIndexOf(")");
                    String modeLetters = prefixSegment.substring(firstBracket, secondBracket);
                    String modeSymbols = prefixSegment.substring(secondBracket + 1);
                    if (modeLetters.length() == modeSymbols.length()) { // just to make sure nothing funny is going on
                        // recreate the _userPrefixes table with the server specific info
                        _userPrefixes = new HashMap<>();
                        for (int x = 0; x < modeLetters.length(); x++) {
                            _userPrefixes.put(modeLetters.charAt(x) + "", modeSymbols.charAt(x) + "");
                        }
                    }
                }
            }
        }
        this.onServerResponse(code, response);
    }

    /**
     * This method is called when we receive a numeric response from the
     * IRC server.
     * <p>
     * Numerics in the range from 001 to 099 are used for client-server
     * connections only and should never travel between servers. Replies
     * generated in response to commands are found in the range from 200
     * to 399. Error replies are found in the range from 400 to 599.
     * <p>
     * For example, we can use this method to discover the topic of a
     * channel when we join it. If we join the channel #test which
     * has a topic of &quot;I am King of Test&quot; then the response
     * will be &quot;{@code PircBot #test :I Am King of Test}&quot;
     * with a code of 332 to signify that this is a topic.
     * (This is just an example - note that overriding the
     * {@code onTopic} method is an easier way of finding the
     * topic for a channel). Check the IRC RFC for the full list of other
     * command response codes.
     * <p>
     * PircBot implements the interface ReplyConstants, which contains
     * contstants that you may find useful here.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param code     The three-digit numerical code for the response.
     * @param response The full response from the IRC server.
     * @see ReplyConstants
     */
    protected void onServerResponse(int code, String response) {
        if (code == RPL_WHOISUSER) {
            // parse the whois for registering user
            String[] reply = response.split(" ");
            String nick = reply[1];
            String ident = nick + "!" + reply[2] + "@" + reply[3];
            PendingInvite invite;
            synchronized (_users) {
                invite = _pendingInvites.get(nick);
                if (invite == null) {
                    return;
                }
                removeNick(_pendingInvites, nick);
                // Built again from the user database on the next message from this nick
                removeNick(_users, nick);
            }
            if (System.currentTimeMillis() - invite.time() <= PENDING_INVITE_TIMEOUT_MILLIS) {
                UserDetails.storeIdent(this, invite.ftpUser(), ident);
            }
        }
    }

    /**
     * This method is called when we receive a user list from the server
     * after joining a channel.
     * <p>
     * Shortly after joining a channel, the IRC server sends a list of all
     * users in that channel. The PircBot collects this information and
     * calls this method as soon as it has the full list.
     * <p>
     * To obtain the nick of each user in the channel, call the getNick()
     * method on each User object in the array.
     * <p>
     * At a later time, you may call the getUsers method to obtain an
     * up to date list of the users in the channel.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel The name of the channel.
     * @param users   An array of User objects belonging to this channel.
     * @see IrcUser
     * @since PircBot 1.0.0
     */
    protected void onUserList(String channel, IrcUser[] users) {
        logger.debug("Ignoring onUserList for {} with users: {}", channel, Arrays.toString(users));
    }

    /**
     * This method is called whenever a message is sent to a channel.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel  The channel to which the message was sent.
     * @param sender   The nick of the person who sent the message.
     * @param login    The login of the person who sent the message.
     * @param hostname The hostname of the person who sent the message.
     * @param message  The actual message sent to the channel.
     */
    protected void onMessage(String channel, String sender, String login, String hostname, String message) {
        boolean cut = false;
        if (_config.getBlowfishEnabled()) {
            if (message.startsWith("+OK ") || message.startsWith("mcps ")) {
                BlowfishManager chanCipher = _ciphers.get(channel);
                if (chanCipher == null) {
                    logger.error("Received encrypted message in channel {} but no Blowfish key is set for the channel!",
                            channel);
                    return;
                }
                logger.debug("Encrypted message: {}", message);
                DecryptedText decrypted = chanCipher.decryptLine(message);
                if (decrypted == null) {
                    return;
                }
                // Drop CR/LF/NUL from the decrypted text, they would start a new IRC line
                message = removeLineBreaks(decrypted.text());
                cut = decrypted.cut();
                if (logger.isDebugEnabled()) {
                    logger.debug("Decrypted message: {}", maskCommandForLog(message));
                }
            } else {
                // means we got an unencrypted line from a chan that should be encrypted
                if (_config.getBlowfishPunish()) {
                    punishUnencryptedUser(sender, sender + "!" + login + "@" + hostname);
                }
                return;
            }
        }
        // Check if the message is a command we should respond to, a cut line could
        // run a command with missing arguments. Cut detection is best effort (a cut on
        // a block boundary is not seen), so this usually, not always, stops such a command.
        if (message.startsWith(_config.getCommandTrigger())) {
            if (cut) {
                logger.debug("Not running command from {} in {}, the encrypted line was cut", sender, channel);
            } else {
                handleCommand(channel, sender, sender + "!" + login + "@" + hostname, message, true);
            }
        }

        sendtoListener(channel, sender, sender + "!" + login + "@" + hostname, message);
    }

    /**
     * This method is called whenever a private message is sent to the PircBot.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param sender   The nick of the person who sent the private message.
     * @param login    The login of the person who sent the private message.
     * @param hostname The hostname of the person who sent the private message.
     * @param message  The actual message.
     */
    protected void onPrivateMessage(String sender, String login, String hostname, String message) {
        boolean cut = false;
        if (_config.getBlowfishEnabled()) {
            if (message.startsWith("+OK ") || message.startsWith("mcps ")) {
                BlowfishManager cipher = getUserDetails(sender, sender + "!" + login + "@" + hostname).getBlowCipher();
                if (cipher == null) {
                    /*
                     * We don't have a Blowfish key for this user already, there either
                     * isn't one in the user DB or we can't identify the user, if DH1080
                     * is enabled a session has been initiated but it doesn't help
                     * with this message so just ignore it
                     */
                    return;
                }
                DecryptedText decrypted = cipher.decryptLine(message);
                if (decrypted == null) {
                    return;
                }
                // Drop CR/LF/NUL from the decrypted text, they would start a new IRC line
                message = removeLineBreaks(decrypted.text());
                cut = decrypted.cut();
            } else {
                if (knowsNick(sender) && isWithinLimit(isKnownLinkedUser(sender, sender + "!" + login + "@" + hostname)
                        ? _linkedKeyHintLimiter : _keyHintLimiter,
                        "private messages without encryption", limitKey(hostname), sender)) {
                    StringBuilder reply = new StringBuilder("Use site command ");
                    if (_config.getDH1080Enabled()) {
                        reply.append("or DH1080 key-exchange ");
                    }
                    reply.append("to set a BlowfishManager key before sending a private message");
                    sendMessage(sender, reply.toString());
                }
                // means we got an unencrypted line from a user that should be encrypted
                if (_config.getBlowfishPunish()) {
                    punishUnencryptedUser(sender, sender + "!" + login + "@" + hostname);
                }
                return;
            }
        }
        // Check if the message is a command we should respond to, a cut line could
        // run a command with missing arguments. Cut detection is best effort (a cut on
        // a block boundary is not seen), so this usually, not always, stops such a command.
        if (message.startsWith(_config.getCommandTrigger())) {
            if (cut) {
                logger.debug("Not running command from {}, the encrypted line was cut", sender);
            } else {
                handleCommand(null, sender, sender + "!" + login + "@" + hostname, message, false);
            }
        }

        sendtoListener(null, sender, sender + "!" + login + "@" + hostname, message);
    }

    /**
     * This method is called whenever an ACTION is sent from a user. E.g.
     * such events generated by typing "/me goes shopping" in most IRC clients.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param sender   The nick of the user that sent the action.
     * @param login    The login of the user that sent the action.
     * @param hostname The hostname of the user that sent the action.
     * @param target   The target of the action, be it a channel or our nick.
     * @param action   The action carried out by the user.
     */
    protected void onAction(String sender, String login, String hostname, String target, String action) {
        logger.debug("Ignoring onAction, sender: {}, login: {}, hostname: {}, target: {}, action: {}", sender, login,
                hostname, target, action);
    }

    /**
     * This method is called whenever we receive a notice.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param sourceNick     The nick of the user that sent the notice.
     * @param sourceLogin    The login of the user that sent the notice.
     * @param sourceHostname The hostname of the user that sent the notice.
     * @param target         The target of the notice, be it our nick or a channel
     *                       name.
     * @param notice         The notice message.
     */
    protected void onNotice(String sourceNick, String sourceLogin, String sourceHostname, String target,
            String notice) {
        if (!target.equalsIgnoreCase(getNick())) {
            logger.debug("Ignoring notice as it is not directed against the bot, got {} and our nick is {}", target,
                    getNick());
            return;
        }
        // We only care for DH1080 exchange messages
        if (!notice.startsWith("DH1080")) {
            logger.debug("Ignoring notice {} as it does not start with DH1080", notice);
            return;
        }
        // We do not care for DH1080 notices if it is not enabled
        if (!(_config.getDH1080Enabled() && _config.getBlowfishEnabled())) {
            logger.debug("DH1080 is disabled, not handling notice");
            return;
        }
        DH1080.Message message = DH1080.parseMessage(notice);
        if (message == null) {
            logger.warn("Received malformed or unknown DH1080 message from {}: {}", sourceNick, notice);
            return;
        }
        DH1080 exchange;
        String exchangeKey = message.publicKey();
        // The peer's mode token decides the key mode, see DH1080.negotiateMode
        String blowfishMode = DH1080.negotiateMode(message.modeToken(), _config.getDH1080CBCEnabled(),
                _config.getDH1080ECBEnabled());

        if (message.command().equals(DH1080.INIT)) {
            if (blowfishMode == null) {
                logger.warn("Refusing {} from {}: mode [{}] is unknown or disabled (blowfish.dh1080.cbc={}, blowfish.dh1080.ecb={})",
                        DH1080.INIT, sourceNick, message.modeToken() == null ? "none, ECB" : message.modeToken(),
                        _config.getDH1080CBCEnabled(), _config.getDH1080ECBEnabled());
                return;
            }
            if (DH1080.isNotAValidPublicKey(exchangeKey)) {
                logger.warn("Received malformed public key");
                return;
            }
            // Only a request that would be answered counts, and it counts before the key computation
            if (!isDH1080InitWithinLimit(sourceNick, sourceLogin, sourceHostname)) {
                return;
            }
            exchange = new DH1080();
            // The key from their exchange replaces ours: drop the exchange we may have started,
            // otherwise its reply (if they still send one) would store a different key
            _dh1080.cancel(sourceNick);
            // Send our public key back to the sender, with " CBC" only for a CBC key as FiSH 10 does
            sendNotice(sourceNick, DH1080.FINISH + " " + exchange.getPublicKey() + DH1080.modeSuffix(blowfishMode));
        } else {
            // DH1080_FINISH, the reply to an exchange we initiated
            if (blowfishMode == null) {
                // The peer has already set a key in the mode it answered with, we cannot use it.
                // Older clients that ignore " CBC" answer this way to every DH1080_INIT, so the
                // refused exchange is kept until it times out: no new DH1080_INIT before then.
                if (_dh1080.refuse(sourceNick)) {
                    logger.warn("Refusing {} from {}: peer answered with mode [{}] which is unknown or disabled (blowfish.dh1080.cbc={}, blowfish.dh1080.ecb={}), no new exchange for {} seconds",
                            DH1080.FINISH, sourceNick, message.modeToken() == null ? "none, ECB" : message.modeToken(),
                            _config.getDH1080CBCEnabled(), _config.getDH1080ECBEnabled(),
                            DH1080Exchanges.TIMEOUT_MILLIS / 1000);
                } else {
                    logger.warn("Ignoring DH1080_FINISH from {} as no key exchange with them is in progress (or it timed out)", sourceNick);
                }
                return;
            }
            // For security reasons the DH1080 object is removed as we no longer need it
            exchange = _dh1080.finish(sourceNick);
            if (exchange == null) {
                logger.warn("Ignoring DH1080_FINISH from {} as no key exchange with them is in progress (or it timed out)", sourceNick);
                return;
            }
        }
        String secretKey = exchange.getSharedSecret(exchangeKey);
        if (secretKey == null) {
            logger.error("Unable to calculate a shared secret key");
            return;
        }
        getUserDetails(sourceNick, sourceNick + "!" + sourceLogin + "@" + sourceHostname).setBlowCipher(secretKey,
                blowfishMode);
    }

    /**
     * This method is called whenever someone (possibly us) joins a channel
     * which we are on.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel  The channel which somebody joined.
     * @param sender   The nick of the user who joined the channel.
     * @param login    The login of the user who joined the channel.
     * @param hostname The hostname of the user who joined the channel.
     */
    protected void onJoin(String channel, String sender, String login, String hostname) {
        logger.debug("Ignoring onJoin, channel: {}, sender: {}, login: {}, hostname: {}", channel, sender, login,
                hostname);
    }

    /**
     * This method is called whenever someone (possibly us) parts a channel
     * which we are on.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel  The channel which somebody parted from.
     * @param sender   The nick of the user who parted from the channel.
     * @param login    The login of the user who parted from the channel.
     * @param hostname The hostname of the user who parted from the channel.
     */
    protected void onPart(String channel, String sender, String login, String hostname) {
        logger.debug("onPart, channel: {}, sender: {}, login: {}, hostname: {}", channel, sender, login, hostname);
        // Check whether the parting user is still in another channel with us, if not
        // tidy up
        if (isUnknownNick(sender)) {
            synchronized (_users) {
                removeNick(_users, sender);
            }
        }
    }

    /**
     * This method is called whenever someone (possibly us) changes nick on any
     * of the channels that we are on.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param oldNick  The old nick.
     * @param login    The login of the user.
     * @param hostname The hostname of the user.
     * @param newNick  The new nick.
     */
    protected void onNickChange(String oldNick, String login, String hostname, String newNick) {
        logger.debug("onNickChange: oldNick: {}, login: {}, hostname: {}, newNick: {}", oldNick, login, hostname,
                newNick);
        synchronized (_users) {
            removeNick(_pendingInvites, oldNick);
            UserDetails user = removeNick(_users, oldNick);
            // Only follow the nick change if the entry belongs to the user changing nick,
            // a stale entry left by an earlier user of the old nick is dropped
            if (user != null && user.isIdent(oldNick + "!" + login + "@" + hostname)) {
                user.setNick(newNick, newNick + "!" + login + "@" + hostname);
                _users.put(newNick, user);
            }
        }
    }

    /**
     * This method is called whenever someone (possibly us) is kicked from
     * any of the channels that we are in.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel from which the recipient was kicked.
     * @param kickerNick     The nick of the user who performed the kick.
     * @param kickerLogin    The login of the user who performed the kick.
     * @param kickerHostname The hostname of the user who performed the kick.
     * @param recipientNick  The unfortunate recipient of the kick.
     * @param reason         The reason given by the user who performed the kick.
     */
    protected void onKick(String channel, String kickerNick, String kickerLogin, String kickerHostname,
            String recipientNick, String reason) {
        logger.debug(
                "onKick: channel: {}, kickerNick: {}, kickerLogin: {}, kickerHostname: {}, recipientNick: {}, reason: {}",
                channel, kickerNick, kickerLogin, kickerHostname, recipientNick, reason);
        // Check whether the kicked user is still in another channel with us, if not
        // tidy up
        synchronized (_users) {
            removeNick(_pendingInvites, recipientNick);
            if (isUnknownNick(recipientNick)) {
                removeNick(_users, recipientNick);
            }
        }
    }

    /**
     * This method is called whenever someone (possibly us) quits from the
     * server. We will only observe this if the user was in one of the
     * channels to which we are connected.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param sourceNick     The nick of the user that quit from the server.
     * @param sourceLogin    The login of the user that quit from the server.
     * @param sourceHostname The hostname of the user that quit from the server.
     * @param reason         The reason given for quitting the server.
     */
    protected void onQuit(String sourceNick, String sourceLogin, String sourceHostname, String reason) {
        logger.debug("onQuit: sourceNick: {}, sourceLogin: {}, sourceHostname: {}, reason: {}", sourceNick, sourceLogin,
                sourceHostname, reason);
        // Remove userDetails if we have them
        synchronized (_users) {
            removeNick(_pendingInvites, sourceNick);
            removeNick(_users, sourceNick);
        }
    }

    /**
     * This method is called whenever a user sets the topic, or when
     * PircBot joins a new channel and discovers its topic.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel The channel that the topic belongs to.
     * @param topic   The topic for the channel.
     * @param setBy   The nick of the user that set the topic.
     * @param date    When the topic was set (milliseconds since the epoch).
     * @param changed True if the topic has just been changed, false if
     *                the topic was already there.
     */
    protected void onTopic(String channel, String topic, String setBy, long date, boolean changed) {
        logger.debug("ignoring onTopic: channel: {}, topic: {}, setBy: {}, date: {}, changed: {}", channel, topic,
                setBy, date, changed);
    }

    /**
     * After calling the listChannels() method in PircBot, the server
     * will start to send us information about each channel on the
     * server. You may override this method in order to receive the
     * information about each channel as soon as it is received.
     * <p>
     * Note that certain channels, such as those marked as hidden,
     * may not appear in channel listings.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel   The name of the channel.
     * @param userCount The number of users visible in this channel.
     * @param topic     The topic for this channel.
     * @see #listChannels() listChannels
     */
    protected void onChannelInfo(String channel, int userCount, String topic) {
        logger.debug("ignoring onChannelInfo: channel: {}, userCount: {}, topic: {}", channel, userCount, topic);
    }

    /**
     * Called when the mode of a channel is set. We process this in
     * order to call the appropriate onOp, onDeop, etc method before
     * finally calling the override-able onMode method.
     * <p>
     * Note that this method is private and is not intended to appear
     * in the javadoc generated documentation.
     *
     * @param target         The channel or nick that the mode operation applies to.
     * @param sourceNick     The nick of the user that set the mode.
     * @param sourceLogin    The login of the user that set the mode.
     * @param sourceHostname The hostname of the user that set the mode.
     * @param mode           The mode that has been set.
     */
    private void processMode(String target, String sourceNick, String sourceLogin, String sourceHostname, String mode) {

        if (_channelPrefixes.indexOf(target.charAt(0)) >= 0) {
            // The mode of a channel is being changed.
            // target = channel
            StringTokenizer tok = new StringTokenizer(mode);
            String[] params = new String[tok.countTokens()];

            int t = 0;
            while (tok.hasMoreTokens()) {
                params[t] = tok.nextToken();
                t++;
            }

            char pn = ' ';
            int p = 1;

            // All of this is very large and ugly, but it's the only way of providing
            // what the users want :-/
            for (int i = 0; i < params[0].length(); i++) {
                char atPos = params[0].charAt(i);

                if (atPos == '+' || atPos == '-') {
                    pn = atPos;
                } else if (_userPrefixes.containsKey(atPos + "")) {
                    this.updateUser(target, pn, _userPrefixes.get(atPos + ""), params[p]);
                    // now deal with the known(standard) user modes
                    if (atPos == 'o') {
                        if (pn == '+') {
                            onOp(target, sourceNick, sourceLogin, sourceHostname, params[p]);
                        } else {
                            onDeop(target, sourceNick, sourceLogin, sourceHostname, params[p]);
                        }
                    } else if (atPos == 'v') {
                        if (pn == '+') {
                            onVoice(target, sourceNick, sourceLogin, sourceHostname, params[p]);
                        } else {
                            onDeVoice(target, sourceNick, sourceLogin, sourceHostname, params[p]);
                        }
                    }
                    p++;

                } else if (atPos == 'k') {
                    if (pn == '+') {
                        onSetChannelKey(target, sourceNick, sourceLogin, sourceHostname, params[p]);
                    } else {
                        onRemoveChannelKey(target, sourceNick, sourceLogin, sourceHostname, params[p]);
                    }
                    p++;
                } else if (atPos == 'l') {
                    if (pn == '+') {
                        onSetChannelLimit(target, sourceNick, sourceLogin, sourceHostname, Integer.parseInt(params[p]));
                        p++;
                    } else {
                        onRemoveChannelLimit(target, sourceNick, sourceLogin, sourceHostname);
                    }
                } else if (atPos == 'b') {
                    if (pn == '+') {
                        onSetChannelBan(target, sourceNick, sourceLogin, sourceHostname, params[p]);
                    } else {
                        onRemoveChannelBan(target, sourceNick, sourceLogin, sourceHostname, params[p]);
                    }
                    p++;
                } else if (atPos == 't') {
                    if (pn == '+') {
                        onSetTopicProtection(target, sourceNick, sourceLogin, sourceHostname);
                    } else {
                        onRemoveTopicProtection(target, sourceNick, sourceLogin, sourceHostname);
                    }
                } else if (atPos == 'n') {
                    if (pn == '+') {
                        onSetNoExternalMessages(target, sourceNick, sourceLogin, sourceHostname);
                    } else {
                        onRemoveNoExternalMessages(target, sourceNick, sourceLogin, sourceHostname);
                    }
                } else if (atPos == 'i') {
                    if (pn == '+') {
                        onSetInviteOnly(target, sourceNick, sourceLogin, sourceHostname);
                    } else {
                        onRemoveInviteOnly(target, sourceNick, sourceLogin, sourceHostname);
                    }
                } else if (atPos == 'm') {
                    if (pn == '+') {
                        onSetModerated(target, sourceNick, sourceLogin, sourceHostname);
                    } else {
                        onRemoveModerated(target, sourceNick, sourceLogin, sourceHostname);
                    }
                } else if (atPos == 'p') {
                    if (pn == '+') {
                        onSetPrivate(target, sourceNick, sourceLogin, sourceHostname);
                    } else {
                        onRemovePrivate(target, sourceNick, sourceLogin, sourceHostname);
                    }
                } else if (atPos == 's') {
                    if (pn == '+') {
                        onSetSecret(target, sourceNick, sourceLogin, sourceHostname);
                    } else {
                        onRemoveSecret(target, sourceNick, sourceLogin, sourceHostname);
                    }
                }
            }

            this.onMode(target, sourceNick, sourceLogin, sourceHostname, mode);
        } else {
            // The mode of a user is being changed.
            // target = nick
            this.onUserMode(target, sourceNick, sourceLogin, sourceHostname, mode);
        }
    }

    /**
     * Called when the mode of a channel is set.
     * <p>
     * You may find it more convenient to decode the meaning of the mode
     * string by overriding the onOp, onDeOp, onVoice, onDeVoice,
     * onChannelKey, onDeChannelKey, onChannelLimit, onDeChannelLimit,
     * onChannelBan or onDeChannelBan methods as appropriate.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel that the mode operation applies to.
     * @param sourceNick     The nick of the user that set the mode.
     * @param sourceLogin    The login of the user that set the mode.
     * @param sourceHostname The hostname of the user that set the mode.
     * @param mode           The mode that has been set.
     */
    protected void onMode(String channel, String sourceNick, String sourceLogin, String sourceHostname, String mode) {
    }

    /**
     * Called when the mode of a user is set.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param targetNick     The nick that the mode operation applies to.
     * @param sourceNick     The nick of the user that set the mode.
     * @param sourceLogin    The login of the user that set the mode.
     * @param sourceHostname The hostname of the user that set the mode.
     * @param mode           The mode that has been set.
     * @since PircBot 1.2.0
     */
    protected void onUserMode(String targetNick, String sourceNick, String sourceLogin, String sourceHostname,
            String mode) {
    }

    /**
     * Called when a user (possibly us) gets granted operator status for a channel.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @param recipient      The nick of the user that got 'opped'.
     * @since PircBot 0.9.5
     */
    protected void onOp(String channel, String sourceNick, String sourceLogin, String sourceHostname,
            String recipient) {
    }

    /**
     * Called when a user (possibly us) gets operator status taken away.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @param recipient      The nick of the user that got 'deopped'.
     * @since PircBot 0.9.5
     */
    protected void onDeop(String channel, String sourceNick, String sourceLogin, String sourceHostname,
            String recipient) {
    }

    /**
     * Called when a user (possibly us) gets voice status granted in a channel.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @param recipient      The nick of the user that got 'voiced'.
     * @since PircBot 0.9.5
     */
    protected void onVoice(String channel, String sourceNick, String sourceLogin, String sourceHostname,
            String recipient) {
    }

    /**
     * Called when a user (possibly us) gets voice status removed.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @param recipient      The nick of the user that got 'devoiced'.
     * @since PircBot 0.9.5
     */
    protected void onDeVoice(String channel, String sourceNick, String sourceLogin, String sourceHostname,
            String recipient) {
    }

    /**
     * Called when a channel key is set. When the channel key has been set,
     * other users may only join that channel if they know the key. Channel keys
     * are sometimes referred to as passwords.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @param key            The new key for the channel.
     * @since PircBot 0.9.5
     */
    protected void onSetChannelKey(String channel, String sourceNick, String sourceLogin, String sourceHostname,
            String key) {
    }

    /**
     * Called when a channel key is removed.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @param key            The key that was in use before the channel key was
     *                       removed.
     * @since PircBot 0.9.5
     */
    protected void onRemoveChannelKey(String channel, String sourceNick, String sourceLogin, String sourceHostname,
            String key) {
    }

    /**
     * Called when a user limit is set for a channel. The number of users in
     * the channel cannot exceed this limit.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @param limit          The maximum number of users that may be in this channel
     *                       at the same time.
     * @since PircBot 0.9.5
     */
    protected void onSetChannelLimit(String channel, String sourceNick, String sourceLogin, String sourceHostname,
            int limit) {
    }

    /**
     * Called when the user limit is removed for a channel.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @since PircBot 0.9.5
     */
    protected void onRemoveChannelLimit(String channel, String sourceNick, String sourceLogin, String sourceHostname) {
    }

    /**
     * Called when a user (possibly us) gets banned from a channel. Being
     * banned from a channel prevents any user with a matching hostmask from
     * joining the channel. For this reason, most bans are usually directly
     * followed by the user being kicked :-)
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @param hostmask       The hostmask of the user that has been banned.
     * @since PircBot 0.9.5
     */
    protected void onSetChannelBan(String channel, String sourceNick, String sourceLogin, String sourceHostname,
            String hostmask) {
    }

    /**
     * Called when a hostmask ban is removed from a channel.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @param hostmask       The hostmask of the ban that is removed
     * @since PircBot 0.9.5
     */
    protected void onRemoveChannelBan(String channel, String sourceNick, String sourceLogin, String sourceHostname,
            String hostmask) {
    }

    /**
     * Called when topic protection is enabled for a channel. Topic protection
     * means that only operators in a channel may change the topic.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @since PircBot 0.9.5
     */
    protected void onSetTopicProtection(String channel, String sourceNick, String sourceLogin, String sourceHostname) {
    }

    /**
     * Called when topic protection is removed for a channel.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @since PircBot 0.9.5
     */
    protected void onRemoveTopicProtection(String channel, String sourceNick, String sourceLogin,
            String sourceHostname) {
    }

    /**
     * Called when a channel is set to only allow messages from users that
     * are in the channel.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @since PircBot 0.9.5
     */
    protected void onSetNoExternalMessages(String channel, String sourceNick, String sourceLogin,
            String sourceHostname) {
    }

    /**
     * Called when a channel is set to allow messages from any user, even
     * if they are not actually in the channel.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @since PircBot 0.9.5
     */
    protected void onRemoveNoExternalMessages(String channel, String sourceNick, String sourceLogin,
            String sourceHostname) {
    }

    /**
     * Called when a channel is set to 'invite only' mode. A user may only
     * join the channel if they are invited by someone who is already in the
     * channel.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @since PircBot 0.9.5
     */
    protected void onSetInviteOnly(String channel, String sourceNick, String sourceLogin, String sourceHostname) {
    }

    /**
     * Called when a channel has 'invite only' removed.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @since PircBot 0.9.5
     */
    protected void onRemoveInviteOnly(String channel, String sourceNick, String sourceLogin, String sourceHostname) {
    }

    /**
     * Called when a channel is set to 'moderated' mode. If a channel is
     * moderated, then only users who have been 'voiced' or 'opped' may speak
     * or change their nicks.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @since PircBot 0.9.5
     */
    protected void onSetModerated(String channel, String sourceNick, String sourceLogin, String sourceHostname) {
    }

    /**
     * Called when a channel has moderated mode removed.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @since PircBot 0.9.5
     */
    protected void onRemoveModerated(String channel, String sourceNick, String sourceLogin, String sourceHostname) {
    }

    /**
     * Called when a channel is marked as being in private mode.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @since PircBot 0.9.5
     */
    protected void onSetPrivate(String channel, String sourceNick, String sourceLogin, String sourceHostname) {
    }

    /**
     * Called when a channel is marked as not being in private mode.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @since PircBot 0.9.5
     */
    protected void onRemovePrivate(String channel, String sourceNick, String sourceLogin, String sourceHostname) {
    }

    /**
     * Called when a channel is set to be in 'secret' mode. Such channels
     * typically do not appear on a server's channel listing.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @since PircBot 0.9.5
     */
    protected void onSetSecret(String channel, String sourceNick, String sourceLogin, String sourceHostname) {
    }

    /**
     * Called when a channel has 'secret' mode removed.
     * <p>
     * This is a type of mode change and is also passed to the onMode
     * method in the PircBot class.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param channel        The channel in which the mode change took place.
     * @param sourceNick     The nick of the user that performed the mode change.
     * @param sourceLogin    The login of the user that performed the mode change.
     * @param sourceHostname The hostname of the user that performed the mode
     *                       change.
     * @since PircBot 0.9.5
     */
    protected void onRemoveSecret(String channel, String sourceNick, String sourceLogin, String sourceHostname) {
    }

    /**
     * Called when we are invited to a channel by a user.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param targetNick     The nick of the user being invited - should be us!
     * @param sourceNick     The nick of the user that sent the invitation.
     * @param sourceLogin    The login of the user that sent the invitation.
     * @param sourceHostname The hostname of the user that sent the invitation.
     * @param channel        The channel that we're being invited to.
     * @since PircBot 0.9.5
     */
    protected void onInvite(String targetNick, String sourceNick, String sourceLogin, String sourceHostname,
            String channel) {
        if (_config.getChannelAutoJoin()) {
            for (ChannelConfig chan : _config.getChannels()) {
                if (chan.getName().equalsIgnoreCase(channel)) {
                    if (!isWithinLimit(_inviteLimiter, "invites", chan.getName(), sourceNick)) {
                        return;
                    }
                    if (!hasUsableBlowfishSettings(chan)) {
                        return;
                    }
                    BlowfishManager cipher = null;
                    joinChannel(chan);
                    if (_config.getBlowfishEnabled()) {
                        cipher = new BlowfishManager(chan.getBlowKey(), chan.getBlowMode(), _config.getBlowfishEcbFallback());
                        _ciphers.put(chan.getName(), cipher);
                    }
                    _writers.put(chan.getName(), new OutputWriter(this, chan.getName(), cipher));
                    break;
                }
            }
        }
    }

    /**
     * Answers a CTCP request, unless ctcp.reply=false or there were too many requests. The reply
     * is sent at once, so that a PING gives a useful time, and never waits in the output queue:
     * a dropped reply does no harm and the announces are not delayed.
     */
    private void sendCTCPReply(String nick, String hostname, String reply) {
        if (_config.getCTCPReply() && isWithinLimit(_ctcpLimiter, "CTCP requests", limitKey(hostname), nick)) {
            this.sendRawLine("NOTICE " + nick + " :\u0001" + reply + "\u0001");
        }
    }

    /**
     * @param what what is limited, for the log
     * @param key  who (or what) the request is counted for
     * @param nick the nick that sent the request, for the log
     * @return false if the request is over the limit and must be dropped, this is logged at most
     * once per {@link RateLimiter#LOG_INTERVAL_MILLIS}
     */
    private static boolean isWithinLimit(RateLimiter limiter, String what, String key, String nick) {
        if (limiter.accept(key)) {
            return true;
        }
        logRefused(limiter, what, key, nick);
        return false;
    }

    private static void logRefused(RateLimiter limiter, String what, String key, String nick) {
        long refused = limiter.takeRefusedReport();
        if (refused > 0) {
            logger.warn("Too many {}: {} ignored since the last such line, the latest from {} ({})",
                    what, refused, nick, key);
        }
    }

    /**
     * @return what the requests from hostname are counted for: the host, for an IPv6 address its
     * /64 prefix (one customer usually has all of it)
     */
    static String limitKey(String hostname) {
        String host = hostname.toLowerCase(Locale.ROOT);
        String prefix = UserHandler.ipv6Prefix64(host);
        return prefix != null ? prefix + "/64" : host;
    }

    private boolean isDH1080InitWithinLimit(String nick, String login, String hostname) {
        String what = DH1080.INIT + " messages";
        String ident = nick + "!" + login + "@" + hostname;
        String key = limitKey(hostname);
        boolean linked = isKnownLinkedUser(nick, ident);
        if (!linked) {
            if (_dh1080InitLimiter.refusesSender(key)) {
                logRefused(_dh1080InitLimiter, what, key, nick);
                return false;
            }
            linked = isLinkedUser(nick, ident);
        }
        return isWithinLimit(linked ? _linkedDh1080InitLimiter : _dh1080InitLimiter, what, key, nick);
    }

    /**
     * Limits what users unknown to the site can send in private: every command gets a reply.
     * Commands of linked users are not limited.
     */
    private boolean isPrivateCommandWithinLimit(String nick, String ident) {
        if (isKnownLinkedUser(nick, ident)) {
            return true;
        }
        String what = "private commands from users without a linked ftp user";
        String key = limitKey(ident.substring(ident.lastIndexOf('@') + 1));
        if (_unlinkedCommandLimiter.refusesSender(key)) {
            logRefused(_unlinkedCommandLimiter, what, key, nick);
            return false;
        }
        // Searches the ftp user of a new sender, the command needs these details anyway
        getUserDetails(nick, ident);
        return isLinkedUser(nick, ident) || isWithinLimit(_unlinkedCommandLimiter, what, key, nick);
    }

    /**
     * @return the details kept for nick if they belong to nick!user@host, otherwise null
     */
    private UserDetails knownDetails(String nick, String ident) {
        synchronized (_users) {
            UserDetails user = _users.get(nick);
            return user != null && user.isIdent(ident) ? user : null;
        }
    }

    /**
     * @return true if nick!user@host is known to be linked to an active ftp user, without searching
     * all users for the ident
     */
    private boolean isKnownLinkedUser(String nick, String ident) {
        UserDetails user = knownDetails(nick, ident);
        return user != null && user.getKnownFtpUser() != null && user.getFtpUser() != null;
    }

    /**
     * Like {@link #isKnownLinkedUser}, but searches all users if needed: not more than once per
     * {@link UserDetails#LOOKUP_INTERVAL_MILLIS} for a sender whose details are kept. Creates no
     * details, that could start a DH1080 exchange.
     */
    private boolean isLinkedUser(String nick, String ident) {
        UserDetails user = knownDetails(nick, ident);
        if (user != null) {
            if (user.getKnownFtpUser() != null) {
                return user.getFtpUser() != null;
            }
            if (!user.isLookupDue()) {
                return false;
            }
        }
        try {
            User ftpUser = GlobalContext.getGlobalContext().getUserManager().getUserByIdent(ident, getBotName());
            if (!ftpUser.isDeleted() && !UserDetails.isExpired(ftpUser)) {
                return true;
            }
        } catch (NoSuchUserException e) {
            // not linked
        }
        if (user != null) {
            user.setLookedUp();
        }
        return false;
    }

    /**
     * This method is called whenever we receive a VERSION request.
     * This abstract implementation responds with the PircBot's _version string,
     * so if you override this method, be sure to either mimic its functionality
     * or to call super.onVersion(...);
     *
     * @param sourceNick     The nick of the user that sent the VERSION request.
     * @param sourceLogin    The login of the user that sent the VERSION request.
     * @param sourceHostname The hostname of the user that sent the VERSION request.
     * @param target         The target of the VERSION request, be it our nick or a
     *                       channel name.
     */
    protected void onVersion(String sourceNick, String sourceLogin, String sourceHostname, String target) {
        this.sendCTCPReply(sourceNick, sourceHostname, "VERSION " + _ctcpVersion);
    }

    /**
     * This method is called whenever we receive a PING request from another
     * user.
     * <p>
     * This abstract implementation responds correctly, so if you override this
     * method, be sure to either mimic its functionality or to call
     * super.onPing(...);
     *
     * @param sourceNick     The nick of the user that sent the PING request.
     * @param sourceLogin    The login of the user that sent the PING request.
     * @param sourceHostname The hostname of the user that sent the PING request.
     * @param target         The target of the PING request, be it our nick or a
     *                       channel name.
     * @param pingValue      The value that was supplied as an argument to the PING
     *                       command.
     */
    protected void onPing(String sourceNick, String sourceLogin, String sourceHostname, String target,
            String pingValue) {
        if (pingValue.length() > MAX_CTCP_PING_LENGTH) {
            pingValue = pingValue.substring(0, MAX_CTCP_PING_LENGTH);
        }
        this.sendCTCPReply(sourceNick, sourceHostname, "PING " + pingValue);
    }

    /**
     * The actions to perform when a PING request comes from the server.
     * <p>
     * This sends back a correct response, so if you override this method,
     * be sure to either mimic its functionality or to call
     * super.onServerPing(response);
     *
     * @param response The response that should be given back in your PONG.
     */
    protected void onServerPing(String response) {
        this.sendRawLine("PONG " + response);
    }

    /**
     * This method is called whenever we receive a TIME request.
     * <p>
     * This abstract implementation responds correctly, so if you override this
     * method, be sure to either mimic its functionality or to call
     * super.onTime(...);
     *
     * @param sourceNick     The nick of the user that sent the TIME request.
     * @param sourceLogin    The login of the user that sent the TIME request.
     * @param sourceHostname The hostname of the user that sent the TIME request.
     * @param target         The target of the TIME request, be it our nick or a
     *                       channel name.
     */
    protected void onTime(String sourceNick, String sourceLogin, String sourceHostname, String target) {
        this.sendCTCPReply(sourceNick, sourceHostname, "TIME " + new Date());
    }

    /**
     * This method is called whenever we receive a FINGER request.
     * <p>
     * This abstract implementation responds correctly, so if you override this
     * method, be sure to either mimic its functionality or to call
     * super.onFinger(...);
     *
     * @param sourceNick     The nick of the user that sent the FINGER request.
     * @param sourceLogin    The login of the user that sent the FINGER request.
     * @param sourceHostname The hostname of the user that sent the FINGER request.
     * @param target         The target of the FINGER request, be it our nick or a
     *                       channel name.
     */
    protected void onFinger(String sourceNick, String sourceLogin, String sourceHostname, String target) {
        this.sendCTCPReply(sourceNick, sourceHostname, "FINGER " + _finger);
    }

    /**
     * This method is called whenever we receive a line from the server that
     * the PircBot has not been programmed to recognise.
     * <p>
     * The implementation of this method in the PircBot abstract class
     * performs no actions and may be overridden as required.
     *
     * @param line The raw line that was received from the server.
     */
    protected void onUnknown(String line) {
        // And then there were none :)
    }

    /**
     * Returns the current nick of the bot. Note that if you have just changed
     * your nick, this method will still return the old nick until confirmation
     * of the nick change is received from the server.
     * <p>
     * The nick returned by this method is maintained only by the PircBot
     * class and is guaranteed to be correct in the context of the IRC server.
     *
     * @return The current nick of the bot.
     * @since PircBot 1.0.0
     */
    public String getNick() {
        return _nick;
    }

    /**
     * Sets the internal nick of the bot. This is only to be called by the
     * PircBot class in response to notification of nick changes that apply
     * to us.
     *
     * @param nick The new nick.
     */
    private void setNick(String nick) {
        _nick = nick;
    }

    public String getHostMask() {
        return _hostMask;
    }

    private void setHostMask(String hostMask) {
        _hostMask = hostMask;
    }

    /**
     * Gets the internal finger message of the PircBot.
     *
     * @return The finger message of the PircBot.
     */
    public final String getFinger() {
        return _finger;
    }

    /**
     * Returns whether or not the PircBot is currently connected to a server.
     * The result of this method should only act as a rough guide,
     * as the result may not be valid by the time you act upon it.
     *
     * @return True if and only if the PircBot is currently connected to a server.
     */
    public final synchronized boolean isConnected() {
        return _inputThread != null && _inputThread.isConnected();
    }

    /**
     * Returns the number of milliseconds that will be used to separate
     * consecutive messages to the server from the outgoing message queue.
     *
     * @return Number of milliseconds.
     */
    public final long getMessageDelay() {
        return _config.getMessageDelay();
    }

    /**
     * Returns the name of the last IRC server the PircBot tried to connect to.
     * This does not imply that the connection attempt to the server was
     * successful (we suggest you look at the onConnect method).
     * A value of null is returned if the PircBot has never tried to connect
     * to a server.
     *
     * @return The name of the last machine we tried to connect to. Returns
     *         null if no connection attempts have ever been made.
     */
    public final String getServer() {
        return _server;
    }

    /**
     * Returns the port number of the last IRC server that the PircBot tried
     * to connect to.
     * This does not imply that the connection attempt to the server was
     * successful (we suggest you look at the onConnect method).
     * A value of -1 is returned if the PircBot has never tried to connect
     * to a server.
     *
     * @return The port number of the last IRC server we connected to.
     *         Returns -1 if no connection attempts have ever been made.
     * @since PircBot 0.9.9
     */
    public final int getPort() {
        return _port;
    }

    /**
     * Returns the last password that we used when connecting to an IRC server.
     * This does not imply that the connection attempt to the server was
     * successful (we suggest you look at the onConnect method).
     * A value of null is returned if the PircBot has never tried to connect
     * to a server using a password.
     *
     * @return The last password that we used when connecting to an IRC server.
     *         Returns null if we have not previously connected using a password.
     * @since PircBot 0.9.9
     */
    public final String getPassword() {
        return _password;
    }

    /**
     * A convenient method that accepts an IP address represented as a
     * long and returns an integer array of size 4 representing the same
     * IP address.
     *
     * @param address the long value representing the IP address.
     * @return An int[] of size 4.
     * @since PircBot 0.9.4
     */
    public int[] longToIp(long address) {
        int[] ip = new int[4];
        for (int i = 3; i >= 0; i--) {
            ip[i] = (int) (address % 256);
            address = address / 256;
        }
        return ip;
    }

    /**
     * A convenient method that accepts an IP address represented by a byte[]
     * of size 4 and returns this as a long representation of the same IP
     * address.
     *
     * @param address the byte[] of size 4 representing the IP address.
     * @return a long representation of the IP address.
     * @since PircBot 0.9.4
     */
    public long ipToLong(byte[] address) {
        if (address.length != 4) {
            throw new IllegalArgumentException("byte array must be of length 4");
        }
        long ipNum = 0;
        long multiplier = 1;
        for (int i = 3; i >= 0; i--) {
            int byteVal = (address[i] + 256) % 256;
            ipNum += byteVal * multiplier;
            multiplier *= 256;
        }
        return ipNum;
    }

    /**
     * Returns the encoding used to send and receive lines from
     * the IRC server. Never will return null Use the {@link #setEncoding(Charset)
     * method to change the encoding charset.
     *
     * @return The encoding used to send outgoing messages. Never null
     * @since PircBot 1.0.4
     */
    public Charset getEncoding() {
        return _charset;
    }

    /**
     * Sets the encoding charset to be used when sending or receiving lines
     * from the IRC server. Simply a convenience method for
     * {@link #setEncoding(Charset) }
     *
     * @param charset The charset as a string to use
     * @throws NullPointerException        If the charset is null
     * @throws UnsupportedCharsetException If the passed encoding isn't supported
     *                                     by the JMV
     * @see #setEncoding(Charset)
     * @since PircBot 1.0.4
     */
    public void setEncoding(String charset) throws UnsupportedCharsetException {
        if (charset == null) {
            throw new NullPointerException("Can't set charset to null");
        }

        setEncoding(Charset.forName(charset));
    }

    /**
     * Sets the encoding charset to be used when sending or receiving lines
     * from the IRC server. If set to null, then the platform's default
     * charset is used. You should only use this method if you are
     * trying to send text to an IRC server in a different charset, e.g.
     * "GB2312" for Chinese encoding. If a PircBot is currently connected
     * to a server, then it must reconnect before this change takes effect.
     *
     * @param charset The new encoding charset to be used by PircBot.
     * @throws NullPointerException If the charset is null
     */
    public void setEncoding(Charset charset) {
        if (charset == null) {
            throw new NullPointerException("Can't set charset to null");
        }

        _charset = charset;
    }

    /**
     * Returns the InetAddress used by the PircBot.
     * This can be used to find the I.P. address from which the PircBot is
     * connected to a server.
     *
     * @return The current local InetAddress, or null if never connected.
     * @since PircBot 1.4.4
     */
    public InetAddress getInetAddress() {
        return _inetAddress;
    }

    /**
     * Returns true if and only if the object being compared is the exact
     * same instance as this PircBot. This may be useful if you are writing
     * a multiple server IRC bot that uses more than one instance of PircBot.
     *
     * @return true if and only if Object o is a PircBot and equal to this.
     * @since PircBot 0.9.9
     */
    public boolean equals(Object o) {
        // This probably has the same effect as Object.equals, but that may change...
        if (o instanceof SiteBot) {
            SiteBot other = (SiteBot) o;
            return other == this;
        }
        return false;
    }

    /**
     * Returns the hashCode of this PircBot. This method can be called by hashed
     * collection classes and is useful for managing multiple instances of
     * PircBots in such collections.
     *
     * @return the hash code for this instance of PircBot.
     * @since PircBot 0.9.9
     */
    public int hashCode() {
        return super.hashCode();
    }

    /**
     * Returns a String representation of this object.
     * You may find this useful for debugging purposes, particularly
     * if you are using more than one PircBot instance to achieve
     * multiple server connectivity. The format of
     * this String may change between different versions of PircBot
     * but is currently something of the form
     * {@code
     * Version{PircBot x.y.z Java IRC Bot - www.jibble.org}
     * Connected{true}
     * Server{irc.dal.net}
     * Port{6667}
     * Password{}
     * }
     *
     * @return a String representation of this object.
     * @since PircBot 0.9.10
     */
    public String toString() {
        return "Version{" + _version + "}" + " Connected{" + isConnected() + "}" + " Server{" + _server + "}" + " Port{"
                + _port + "}" + " Password{" + _password + "}";
    }

    /**
     * Returns an array of all users in the specified channel.
     * <p>
     * There are some important things to note about this method:-
     * <ul>
     * <li>This method may not return a full list of users if you call it
     * before the complete nick list has arrived from the IRC server.
     * </li>
     * <li>If you wish to find out which users are in a channel as soon
     * as you join it, then you should override the onUserList method
     * instead of calling this method, as the onUserList method is only
     * called as soon as the full user list has been received.
     * </li>
     * <li>This method will return immediately, as it does not require any
     * interaction with the IRC server.
     * </li>
     * <li>The bot must be in a channel to be able to know which users are
     * in it.
     * </li>
     * </ul>
     *
     * @param channel The name of the channel to list.
     * @return An array of User objects. This array is empty if we are not
     *         in the channel.
     * @see #onUserList(String, IrcUser[]) onUserList
     * @since PircBot 1.0.0
     */
    public final IrcUser[] getUsers(String channel) {
        channel = channel.toLowerCase();
        IrcUser[] userArray = new IrcUser[0];
        synchronized (CHANNELS_LOCK) {
            HashMap<IrcUser, IrcUser> users = _channels.get(channel);
            if (users != null) {
                userArray = new IrcUser[users.size()];
                Iterator<IrcUser> iter = users.values().iterator();
                for (int i = 0; i < userArray.length; i++) {
                    userArray[i] = iter.next();
                }
            }
        }
        return userArray;
    }

    /**
     * Returns an array of all channels that we are in. Note that if you
     * call this method immediately after joining a new channel, the new
     * channel may not appear in this array as it is not possible to tell
     * if the join was successful until a response is received from the
     * IRC server.
     *
     * @return A String array containing the names of all channels that we
     *         are in.
     * @since PircBot 1.0.0
     */
    public final String[] getChannels() {
        String[] channels;
        synchronized (CHANNELS_LOCK) {
            channels = _channels.keySet().toArray(new String[0]);
        }
        return channels;
    }

    /**
     * Disposes of all thread resources used by this PircBot. This may be
     * useful when writing bots or clients that use multiple servers (and
     * therefore multiple PircBot instances) or when integrating a PircBot
     * with an existing program.
     * <p>
     * Each PircBot runs its own threads for dispatching messages from its
     * outgoing message queue and receiving messages from the server.
     * Calling dispose() ensures that these threads are
     * stopped, thus freeing up system resources and allowing the PircBot
     * object to be garbage collected if there are no other references to
     * it.
     * <p>
     * Once a PircBot object has been disposed, it should not be used again.
     * Attempting to use a PircBot that has been disposed may result in
     * unpredictable behaviour.
     *
     * @since 1.2.2
     */
    public synchronized void dispose() {
        // System.out.println("disposing...");
        _outputThread.interrupt();
        _inputThread.dispose();
    }

    /**
     * Add a user to the specified channel in our memory.
     * Overwrite the existing entry if it exists.
     */
    private void addUser(String channel, IrcUser user) {
        channel = channel.toLowerCase();
        synchronized (CHANNELS_LOCK) {
            HashMap<IrcUser, IrcUser> users = _channels.get(channel);
            if (users == null) {
                users = new HashMap<>();
                _channels.put(channel, users);
            }
            users.put(user, user);
        }
    }

    /**
     * Remove a user from the specified channel in our memory.
     */
    private IrcUser removeUser(String channel, String nick) {
        channel = channel.toLowerCase();
        IrcUser user = new IrcUser("", nick);
        synchronized (CHANNELS_LOCK) {
            HashMap<IrcUser, IrcUser> users = _channels.get(channel);
            if (users != null) {
                return users.remove(user);
            }
        }
        return null;
    }

    /**
     * Remove a user from all channels in our memory.
     */
    private void removeUser(String nick) {
        synchronized (CHANNELS_LOCK) {
            for (String channel : _channels.keySet()) {
                this.removeUser(channel, nick);
            }
        }
    }

    /**
     * Rename a user if they appear in any of the channels we know about.
     */
    private void renameUser(String oldNick, String newNick) {
        synchronized (CHANNELS_LOCK) {
            for (String channel : _channels.keySet()) {
                IrcUser user = this.removeUser(channel, oldNick);
                if (user != null) {
                    user = new IrcUser(user.getPrefix(), newNick);
                    this.addUser(channel, user);
                }
            }
        }
    }

    /**
     * Removes an entire channel from our memory of users.
     */
    private void removeChannel(String channel) {
        channel = channel.toLowerCase();
        synchronized (CHANNELS_LOCK) {
            _channels.remove(channel);
        }
    }

    /**
     * Removes all channels from our memory of users.
     */
    private void removeAllChannels() {
        synchronized (CHANNELS_LOCK) {
            _channels = new CaseInsensitiveHashMap<>();
        }
    }

    private void updateUser(String channel, char giveTake, String userPrefix, String nick) {
        channel = channel.toLowerCase();
        synchronized (CHANNELS_LOCK) {
            HashMap<IrcUser, IrcUser> users = _channels.get(channel);
            if (users != null) {
                for (IrcUser userObj : users.values()) {
                    if (userObj.getNick().equalsIgnoreCase(nick)) {
                        if (giveTake == '+') {
                            userObj.addPrefix(userPrefix);
                        } else {
                            if (userObj.hasPrefix(userPrefix)) {
                                userObj.removePrefix(userPrefix);
                            }
                        }
                    }
                }
            }
        }
    }

    private void doNickservCommands() {
        if (_config.getNickservRegNew()) {
            if (_config.getNickservGroup()) {
                sendRawLine(
                        "PRIVMSG nickserv :group " + _config.getNickservNick() + " " + _config.getNickservPassword());
            } else {
                sendRawLine("PRIVMSG nickserv :register " + _config.getNickservPassword() + " "
                        + _config.getNickservEmail());
            }
        }
        sendRawLine("PRIVMSG nickserv :identify " + _config.getNickservPassword());
    }

    private void doChanservInvites() {
        for (String channel : _config.getChanservInvites()) {
            sendRawLine("PRIVMSG chanserv :invite " + channel);
        }
    }

    /**
     * Handles the load of the IRC Commands.
     * Firstly, it checks if {@code conf/plugins/irc/irccommands.conf} exists, if
     * not it halts the daemon.
     * After that it read the file and create a list of the existing commands.
     */
    private void loadCommands() {
        _cmds = GlobalContext.loadCommandConfig("config/commands/irc/" + _confDir);
    }

    /**
     * The HashMap should look like this:<br>
     * <code>
     * Key -> Value<br>
     * "nuke" -> Properties Object for nuke<br>
     * "unnuke" -> Properties Object for unnuke</code>
     */
    public HashMap<String, Properties> getCommands() {
        return _cmds;
    }

    private String maskCommandForLog(String text) {
        SiteBotConfig config = _config;
        return config == null ? text : maskCommandForLog(text, config.getCommandTrigger(), _cmds);
    }

    /**
     * Masks the password or key of a bot command (e.g. "!invite user pass") found in a
     * message or in the text of a raw PRIVMSG line, so the line can be logged. The command
     * is looked up in {@code commands} to find its handler method, so renamed commands
     * are masked too.
     */
    static String maskCommandForLog(String text, String trigger, Map<String, Properties> commands) {
        if (text == null || trigger == null) {
            return text;
        }
        int start = 0;
        int privmsg = text.indexOf(" PRIVMSG ");
        if (privmsg >= 0) {
            int colon = text.indexOf(" :", privmsg + 9);
            if (colon < 0) {
                return text;
            }
            start = colon + 2;
        }
        if (!text.startsWith(trigger, start)) {
            return text;
        }
        int commandStart = start + trigger.length();
        return text.substring(0, commandStart) + LogMasker.maskCommandLine(text.substring(commandStart), commands);
    }

    private void handleCommand(String channel, String sender, String ident, String message, boolean isPublic) {
        // Create a request object for accessing the command and arguments
        IrcRequest request = new IrcRequest(message.substring(_config.getCommandTrigger().length()));

        // Retrieve valid inputs for this command to check if we should act upon it
        boolean proceed = false;
        Properties cmd = _cmds.get(request.getCommand());
        // Check if we know of this command, if not just return
        if (cmd == null) {
            logger.debug("Found line starting with correct command trigger {}, but no matching command found",
                    _config.getCommandTrigger());
            return;
        }
        String inputs = cmd.getProperty("input", "");
        StringTokenizer ist = new StringTokenizer(inputs);
        while (ist.hasMoreTokens()) {
            String token = ist.nextToken();
            if (token.equalsIgnoreCase("all")) {
                // Must be valid
                proceed = true;
                break;
            } else if (token.equalsIgnoreCase("public") && isPublic) {
                proceed = true;
                break;
            } else if (token.equalsIgnoreCase("private") && !isPublic) {
                proceed = true;
                break;
            } else if (isPublic && token.equalsIgnoreCase(channel)) {
                proceed = true;
                break;
            }
        }

        // If we have not found valid inputs, bail out
        if (!proceed) {
            logger.debug("No valid input combination found for command {}", request.getCommand());
            return;
        }

        if (!isPublic && !isPrivateCommandWithinLimit(sender, ident)) {
            return;
        }

        // Find what outputs we should be sending the response to
        ArrayList<OutputWriter> cmdOutputs = new ArrayList<>();
        String outputs = cmd.getProperty("output", "");
        StringTokenizer ost = new StringTokenizer(outputs);
        while (ost.hasMoreTokens()) {
            String token = ost.nextToken();
            if (token.equalsIgnoreCase("public")) {
                cmdOutputs.addAll(_writers.values());
            } else if (token.equalsIgnoreCase("private")) {
                cmdOutputs.add(getUserDetails(sender, ident).getOutputWriter());
            } else if (token.equalsIgnoreCase("source")) {
                if (isPublic) {
                    cmdOutputs.add(_writers.get(channel));
                } else {
                    cmdOutputs.add(getUserDetails(sender, ident).getOutputWriter());
                }
            } else if (token.startsWith("#")) {
                if (_writers.containsKey(token)) {
                    cmdOutputs.add(_writers.get(token));
                }
            }
        }

        // If we have not found valid outputs, bail out
        if (cmdOutputs.isEmpty()) {
            logger.debug("No valid output combination found for command {}", request.getCommand());
            return;
        }

        UserDetails userDetails = getUserDetails(sender, ident);
        ServiceCommand service = userDetails.getCommandSession(cmdOutputs, channel);
        service.setCommands(_cmds);
        try {
            _pool.execute(new CommandThread(request, service, userDetails));
        } catch (RejectedExecutionException e) {
            OutputWriter rejectWriter;
            if (isPublic) {
                rejectWriter = _writers.get(channel);
            } else {
                rejectWriter = getUserDetails(sender, ident).getOutputWriter();
            }
            rejectWriter.sendMessage("All command threads are busy, please wait and try again later");
        }
    }

    UserDetails getUserDetails(String nick, String ident) {
        return getUserDetails(nick, ident, System.currentTimeMillis());
    }

    /**
     * Returns the details (ftp user, blowfish key, output) for the IRC user nick!user@host,
     * creating them if needed. A known entry is only reused for the same nick!user@host:
     * when someone else uses the nick (or the same person from another host) a new entry
     * is built from the user database, so the previous ftp user and key are not inherited.
     * Entries not used for {@link #USER_IDLE_TIMEOUT_MILLIS} are dropped as well.
     */
    UserDetails getUserDetails(String nick, String ident, long now) {
        synchronized (_users) {
            if (now - _lastUserSweep >= USER_SWEEP_INTERVAL_MILLIS) {
                _lastUserSweep = now;
                _users.values().removeIf(u -> isIdle(u, now));
            }
            UserDetails user = _users.get(nick);
            if (user != null && (!user.isIdent(ident) || isIdle(user, now))) {
                logger.debug("Dropping the details known for nick {} ({}), now used by {}", nick, user.getIdent(), ident);
                removeNick(_users, nick);
                user = null;
            }
            if (user != null) {
                user.setLastSeen(now);
                return user;
            }
        }
        // Built without holding the lock: it reads the user database and may start a DH1080 exchange
        UserDetails created = new UserDetails(nick, ident, this);
        synchronized (_users) {
            UserDetails user = _users.get(nick);
            // Another thread may have built the same details meanwhile, use theirs
            if (user == null || !user.isIdent(ident)) {
                user = created;
                _users.put(nick, user);
            }
            user.setLastSeen(now);
            return user;
        }
    }

    private boolean knowsNick(String nick) {
        synchronized (_users) {
            return _users.containsKey(nick);
        }
    }

    private List<UserDetails> copyOfUsers() {
        synchronized (_users) {
            return new ArrayList<>(_users.values());
        }
    }

    /**
     * Forgets the IRC users known to be the ftp user ftpUser, for when their IRC ident was unset
     */
    public void forgetFtpUser(String ftpUser) {
        synchronized (_users) {
            _users.values().removeIf(u -> ftpUser.equals(u.getKnownFtpUser()));
        }
    }

    private static boolean isIdle(UserDetails user, long now) {
        return now - user.getLastSeen() > USER_IDLE_TIMEOUT_MILLIS && !user.hasCommandSessions();
    }

    /**
     * Removes nick from map, CaseInsensitiveHashMap only lower cases the key in get/put/containsKey
     */
    private static <V> V removeNick(CaseInsensitiveHashMap<String, V> map, String nick) {
        return map.remove(nick.toLowerCase());
    }

    protected void initiateDH1080(String nick) {
        if (_config.getDH1080Enabled()) {
            // Ask for CBC when allowed (FiSH 10 default), otherwise send no token which means ECB.
            // The mode actually used is the one the peer answers with in DH1080_FINISH.
            String mode;
            if (_config.getDH1080CBCEnabled()) {
                mode = BlowfishManager.CBC;
            } else if (_config.getDH1080ECBEnabled()) {
                mode = BlowfishManager.ECB;
            } else {
                logger.warn("Not starting a DH1080 exchange with {}: both blowfish.dh1080.cbc and blowfish.dh1080.ecb are disabled", nick);
                return;
            }
            // Store the DH1080 object for use when we get their reply. This is called for every
            // message from a user without a usable key, so only one exchange runs at a time.
            DH1080 exchange = _dh1080.start(nick);
            if (exchange == null) {
                logger.debug("DH1080 exchange with {} already in progress (or refused less than {} seconds ago), not starting another one",
                        nick, DH1080Exchanges.TIMEOUT_MILLIS / 1000);
                return;
            }
            sendNotice(nick, DH1080.INIT + " " + exchange.getPublicKey() + DH1080.modeSuffix(mode));
        }
    }

    private void punishUnencryptedUser(String nick, String ident) {
        String action = _config.getBlowfishPunishAction();
        if (action.equalsIgnoreCase("ban")) {
            for (Entry<String, HashMap<IrcUser, IrcUser>> entry : _channels.entrySet()) {
                for (IrcUser user : entry.getValue().keySet()) {
                    if (user.getNick().equalsIgnoreCase(nick)) {
                        ban(entry.getKey(), ident);
                        kick(entry.getKey(), nick, _config.getBlowfishPunishReason());
                        // Found the user in this chan, no need to check remaining nicks
                        break;
                    }
                }
            }
        } else if (action.equalsIgnoreCase("kick")) {
            for (Entry<String, HashMap<IrcUser, IrcUser>> entry : _channels.entrySet()) {
                for (IrcUser user : entry.getValue().keySet()) {
                    if (user.getNick().equalsIgnoreCase(nick)) {
                        kick(entry.getKey(), nick, _config.getBlowfishPunishReason());
                        // Found the user in this chan, no need to check remaining nicks
                        break;
                    }
                }
            }
        }
    }

    /**
     * Removes CR, LF and NUL from decrypted text (like FiSH does), they cannot be part of an
     * IRC line and must not end up in a line the bot sends
     */
    static String removeLineBreaks(String text) {
        if (text == null) {
            return null;
        }
        return text.replace("\r", "").replace("\n", "").replace("\0", "");
    }

    /**
     * Function to check if we know of a nick on another channel
     *
     * @param nick The nick name to check for in all channels
     * @return true if the nick is not known anymore, otherwise false
     */
    private boolean isUnknownNick(String nick) {
        for (Entry<String, HashMap<IrcUser, IrcUser>> entry : _channels.entrySet()) {
            for (IrcUser user : entry.getValue().keySet()) {
                if (user.getNick().equalsIgnoreCase(nick)) {
                    return false;
                }
            }
        }
        return true;
    }

    public String getBotName() {
        return _name;
    }

    public SiteBotConfig getConfig() {
        return _config;
    }

    private void loadListeners() {
        List<ListenerInterface> listeners = new ArrayList<>();

        Set<Class<? extends ListenerInterface>> sitebotListeners = ServiceTypes.find(ListenerInterface.class);
        try {
            for (Class<? extends ListenerInterface> sitebotListener : sitebotListeners) {
                ListenerInterface listener = sitebotListener.getConstructor().newInstance();
                listeners.add(listener);
            }
        } catch (Exception e) {
            logger.error(
                    "Failed to load plugins for org.drftpd.master.plugins.sitebot extension point 'Listener', possibly the "
                            + "org.drftpd.master.plugins.sitebot extension point definition has changed in the plugin.xml",
                    e);
        }
        _listeners = listeners;
    }

    private void loadAnnouncers(String confDir) {
        // TODO @k2r Load sitebot announcers
        Set<Class<? extends AbstractAnnouncer>> abstractAnnouncers = ServiceTypes.find(AbstractAnnouncer.class);
        try {
            for (Class<? extends AbstractAnnouncer> abstractAnnouncer : abstractAnnouncers) {
                AbstractAnnouncer announcer = abstractAnnouncer.getConstructor().newInstance();
                announcer.setConfDir(_confDir);
                _announcers.add(announcer);
                logger.debug("Loading sitebot announcer from plugin {}", abstractAnnouncer.getSimpleName());
                _eventTypes.addAll(Arrays.asList(announcer.getEventTypes()));
            }
        } catch (Exception e) {
            logger.error(
                    "Failed to load plugins for org.drftpd.master.plugins.sitebot extension point 'Announce', possibly the org.drftpd.master.plugins.sitebot extension point definition has changed in the plugin.xml",
                    e);
        }

        // Add the fallback default type to the eventTypes list
        _eventTypes.add("default");
        _announceConfig = new AnnounceConfig(confDir, _eventTypes, this);

        // Initialise the announcers with the config
        for (AbstractAnnouncer announcer : _announcers) {
            announcer.initialise(_announceConfig, _commandManager.getResourceBundle());
        }
    }

    public CaseInsensitiveConcurrentHashMap<String, OutputWriter> getWriters() {
        return _writers;
    }

    @EventSubscriber
    public void onReloadEvent(ReloadEvent event) {
        logger.info("Reloading config/commands/irc");
        loadCommands();
        _commandManager.initialize(getCommands(), themeDir);
        Properties cfg = ConfigLoader.loadPluginConfig(_confDir + "irc.conf");
        _config = new SiteBotConfig(cfg);
        // Just call joinChannels() , this will join us to any new channels and update
        // details
        // held on any existing ones
        joinChannels();
        // Check whether each channel we are currently in is still listed in the conf,
        // if not then part
        ArrayList<ChannelConfig> channelConfig = _config.getChannels();
        for (String channel : _channels.keySet()) {
            boolean isConf = false;
            for (ChannelConfig confChan : channelConfig) {
                if (confChan.getName().equalsIgnoreCase(channel)) {
                    isConf = true;
                    break;
                }
            }
            if (!isConf) {
                partChannel(channel, "No longer servicing this channel");
            }
        }
        _announceConfig.reload();

        // Ensure that all announcers pickup any changes to the theme files
        for (AbstractAnnouncer announcer : _announcers) {
            announcer.setResourceBundle(_commandManager.getResourceBundle());
        }

        // Update OutputWriters for users, not required for channels as new ones have
        // been constructed in the joinChannels() call
        for (UserDetails userDets : copyOfUsers()) {
            userDets.getOutputWriter().reload();
        }
    }

    @EventSubscriber
    public void onInviteEvent(InviteEvent event) {
        // BINVITE is a failed !invite (bad password), only announced
        if (!event.getTargetBot().equalsIgnoreCase(_name) || !"INVITE".equals(event.getCommand())
                || event.getUser() == null) {
            return;
        }
        if (event.getIrcIdent() != null) {
            // From IRC: the command already stored the ident of its sender, the details
            // of the nick are built again from the user database on its next message
            synchronized (_users) {
                removeNick(_users, event.getIrcNick());
            }
            return;
        }
        // From ftp: the ident of the invited nick is stored for the ftp user when the WHOIS reply arrives
        synchronized (_users) {
            long now = System.currentTimeMillis();
            _pendingInvites.values().removeIf(i -> now - i.time() > PENDING_INVITE_TIMEOUT_MILLIS);
            _pendingInvites.put(event.getIrcNick(), new PendingInvite(event.getUser().getName(), now));
        }
        sendRawLineViaQueue("WHOIS " + event.getIrcNick());
    }

    protected void terminate(String reason) {
        for (UserDetails user : copyOfUsers()) {
            List<ServiceCommand> sessions;
            synchronized (user) {
                sessions = new ArrayList<>(user.getCommandSessions());
            }
            for (ServiceCommand command : sessions) {
                command.abortCommand();
            }
        }
        _isTerminated = true;
        quitServer(reason);
        _pool.shutdown();
        dispose();
    }

    public void setDisconnected(boolean state) {
        _userDisconnected = state;
    }

    class CommandThread implements Runnable {

        private final IrcRequest _request;

        private final ServiceCommand _service;

        private final UserDetails _user;

        private CommandThread(IrcRequest request, ServiceCommand service, UserDetails user) {
            _request = request;
            _service = service;
            _user = user;
        }

        public void run() {
            UserDetails user = _user;
            CommandRequestInterface cmdRequest = _commandManager.newRequest(_request.getCommand(),
                    _request.getArgument(), new DirectoryHandle("/"), user.getFtpUser(), _service,
                    _cmds.get(_request.getCommand()));
            CommandResponseInterface cmdResponse = _commandManager.execute(cmdRequest);
            if (cmdResponse != null) {
                _service.printOutput(new IrcReply(cmdResponse));
            }
            // Remove this command session from the user now we have completed executing it
            user.removeCommandSession(_service);
        }
    }
}

class CommandThreadFactory implements ThreadFactory {

    public static String getIdleThreadName(long threadId) {
        return "SiteBot Command Handler-" + threadId + " - Waiting for commands";
    }

    @Override
    public Thread newThread(Runnable r) {
        Thread t = Executors.defaultThreadFactory().newThread(r);
        t.setName(getIdleThreadName(t.threadId()));
        return t;
    }
}
