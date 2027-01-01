/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 3
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.event.AnnotationProcessor;
import org.drftpd.master.event.EventSubscriber;
import org.drftpd.common.socks.Ident;
import org.drftpd.common.network.ClientServerName;
import org.drftpd.common.network.InetAddressUtils;
import org.drftpd.common.util.BindAddressList;
import org.drftpd.common.util.HostMask;
import org.drftpd.common.util.HostMaskCollection;
import org.drftpd.common.util.PropertyHelper;
import org.drftpd.master.commands.CommandManagerInterface;
import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.master.event.ReloadEvent;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.ConnectionThreadFactory;
import org.drftpd.master.network.FtpReply;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * @version $Id$
 */
public class Master {
    private static final Logger logger = LogManager.getLogger(Master.class.getName());

    private static final String cmdConf = "config/commands/ftp";

    private static final String themeDir = "config/themes/ftp";

    private static Master _master = null;

    private HashMap<String, Properties> _cmds = null;
    private CommandManagerInterface _commandManager = null;
    private final List<BaseFtpConnection> _conns = new CopyOnWriteArrayList<>();
    private ThreadPoolExecutor _pool = null;
    private List<HostMaskCollection> _hostmasks = null;

    /**
     * If you're creating a ConnectionManager object and it's not part of a TestCase
     * you're not doing it correctly, ConnectionManager is a Singleton
     */
    protected Master() {
        getGlobalContext().getSlaveManager().addShutdownHook();
        // Subscribe to events
        AnnotationProcessor.process(this);
    }

    public static void main(String... args) {
        // before anything uses TLS
        ClientServerName.ignore();
        Master.boot();
    }

    public static Master getConnectionManager() {
        if (_master == null) {
            _master = new Master();
        }
        return _master;
    }

    /** master.ip as resolved at startup, see {@link #getBindIPs()} */
    private static volatile BindAddressList _bindIP;

    /** the master.ip value _bindIP was resolved from, null until it is resolved */
    private static volatile String _bindIPSetting;

    /**
     * The addresses of master.ip: the FTP listener binds each of them (all on master.port), and they are the
     * default of master.slave.ip ({@link #getSlaveBindIPs()}) and master.data.ip ({@link #getDataBindIPs()}).
     * One value is read as before; a comma-separated list is new in RFC 0008 phase 2.
     * It is resolved once, the first time it is needed (at startup), and the same addresses are returned
     * afterwards: a reload of master.conf does not change them, see {@link #checkBindIPOnReload(Properties)}.
     *
     * @return the addresses, empty for all interfaces when master.ip is unset or empty
     * @throws IllegalArgumentException when master.ip is set but invalid; the master refuses to start
     */
    public static BindAddressList getBindIPs() {
        if (_bindIPSetting == null) {
            synchronized (Master.class) {
                if (_bindIPSetting == null) {
                    Properties cfg = GlobalContext.getConfig().getMainProperties();
                    BindAddressList bindIP = BindAddressList.resolve(cfg, "master.ip", "master.conf");
                    _bindIP = bindIP;
                    _bindIPSetting = cfg.getProperty("master.ip", "").trim();
                    logger.info("'master.ip' is {}", bindIP.isAllInterfaces()
                            ? "not set, listening on all interfaces"
                            : "'" + _bindIPSetting + "', using " + bindIP.toText());
                }
            }
        }
        return _bindIP;
    }

    /**
     * The first address of master.ip, see {@link #getBindIPs()}.
     *
     * @return the address, or null for all interfaces when master.ip is unset or empty
     */
    public static InetAddress getBindIP() {
        return getBindIPs().first();
    }

    /** master.slave.ip as resolved at startup, see {@link #getSlaveBindIPs()} */
    private static volatile BindAddressList _slaveBindIP;

    /** the master.slave.ip value _slaveBindIP was resolved from ("" when unset), null until it is resolved */
    private static volatile String _slaveBindIPSetting;

    /**
     * The addresses of master.slave.ip: the slave listener (master.bindport) binds each of them.
     * Unset or empty means the addresses of master.ip ({@link #getBindIPs()}), as before this setting existed;
     * {@code *} means all interfaces. Like master.ip it is resolved once, at startup, and kept until a restart.
     *
     * @return the addresses, empty for all interfaces
     * @throws IllegalArgumentException when master.slave.ip (or master.ip) is invalid; the master refuses to start
     */
    public static BindAddressList getSlaveBindIPs() {
        if (_slaveBindIPSetting == null) {
            synchronized (Master.class) {
                if (_slaveBindIPSetting == null) {
                    BindAddressList masterIP = getBindIPs();
                    Properties cfg = GlobalContext.getConfig().getMainProperties();
                    BindAddressList slaveBindIP = BindAddressList.resolveRole(cfg, "master.slave.ip", "master.conf",
                            masterIP);
                    _slaveBindIP = slaveBindIP;
                    _slaveBindIPSetting = cfg.getProperty("master.slave.ip", "").trim();
                    if (_slaveBindIPSetting.isEmpty()) {
                        logger.info("'master.slave.ip' is not set, the slave listener uses master.ip: {}",
                                slaveBindIP.toText());
                    } else {
                        logger.info("'master.slave.ip' is '{}', the slave listener uses {}", _slaveBindIPSetting,
                                slaveBindIP.toText());
                    }
                }
            }
        }
        return _slaveBindIP;
    }

    /**
     * The first address of master.slave.ip, see {@link #getSlaveBindIPs()}.
     *
     * @return the address, or null for all interfaces
     */
    public static InetAddress getSlaveBindIP() {
        return getSlaveBindIPs().first();
    }

    /** master.data.ip as resolved at startup, see {@link #getDataBindIPs()} */
    private static volatile BindAddressList _dataBindIP;

    /** the master.data.ip value _dataBindIP was resolved from ("" when unset), null until it is resolved */
    private static volatile String _dataBindIPSetting;

    /**
     * The addresses of master.data.ip: the master's own passive listeners and active connections (listings).
     * Each connection uses the first address of its peer's family, see {@link BindAddressList#forPeer}.
     * Unset or empty means the addresses of master.ip ({@link #getBindIPs()}), as before this setting existed;
     * {@code *} means all interfaces. When the setting is given (not inherited from one master.ip address), each
     * address is checked with a test bind. Resolved once, at startup, and kept until a restart.
     *
     * @return the addresses, empty for all interfaces
     * @throws IllegalArgumentException when master.data.ip (or master.ip) is invalid or can't be bound; the master
     *                                  refuses to start
     */
    public static BindAddressList getDataBindIPs() {
        if (_dataBindIPSetting == null) {
            synchronized (Master.class) {
                if (_dataBindIPSetting == null) {
                    BindAddressList masterIP = getBindIPs();
                    Properties cfg = GlobalContext.getConfig().getMainProperties();
                    BindAddressList dataBindIP = BindAddressList.resolveRole(cfg, "master.data.ip", "master.conf",
                            masterIP);
                    String setting = cfg.getProperty("master.data.ip", "").trim();
                    if (!setting.isEmpty() || dataBindIP.isList()) {
                        dataBindIP.checkBindable("master.conf");
                    }
                    _dataBindIP = dataBindIP;
                    _dataBindIPSetting = setting;
                    if (setting.isEmpty()) {
                        logger.info("'master.data.ip' is not set, the master's data connections use master.ip: {}",
                                dataBindIP.toText());
                    } else {
                        logger.info("'master.data.ip' is '{}', the master's data connections use {}", setting,
                                dataBindIP.toText());
                    }
                }
            }
        }
        return _dataBindIP;
    }

    /**
     * Called after master.conf was read again: master.ip, master.slave.ip and master.data.ip are only read at
     * startup, say so when one of them changed. The addresses resolved at startup stay in use.
     *
     * @return the keys that changed, empty when none did (or when they were not resolved yet)
     */
    public static List<String> checkBindIPOnReload(Properties cfg) {
        List<String> changed = new ArrayList<>();
        if (cfg == null) {
            return changed;
        }
        if (changedOnReload(cfg, "master.ip", _bindIPSetting, _bindIP)) {
            changed.add("master.ip");
        }
        if (changedOnReload(cfg, "master.slave.ip", _slaveBindIPSetting, _slaveBindIP)) {
            changed.add("master.slave.ip");
        }
        if (changedOnReload(cfg, "master.data.ip", _dataBindIPSetting, _dataBindIP)) {
            changed.add("master.data.ip");
        }
        return changed;
    }

    private static boolean changedOnReload(Properties cfg, String key, String startup, BindAddressList inUse) {
        if (startup == null) {
            return false;
        }
        String now = cfg.getProperty(key, "").trim();
        if (now.equals(startup)) {
            return false;
        }
        logger.warn("'{}' changed in master.conf from '{}' to '{}': this needs a restart of the master,"
                + " it keeps using {} until then", key, startup, now,
                inUse == null ? "all interfaces" : inUse.toText());
        return true;
    }

    public static void boot() {
        System.out.println(GlobalContext.VERSION + " Master starting.");
        System.out.println("https://github.com/drftpd-ng/drftpd");
        System.out.println("Further logging will be done using (mostly) log4j, check logs/");
        // Set current thread name to make it clear in logfiles what is coming from the main master process
        // instead of being named after the wrapper
        Thread.currentThread().setName("Master Main Thread");

        try {
            logger.info("Starting ConnectionManager");

            GlobalContext.getGlobalContext().init();

            // Load our main configuration options
            Properties cfg = GlobalContext.getConfig().getMainProperties();

            getConnectionManager().loadCommands();

            // initialise command manager before accepting connections
            getConnectionManager().initCommandManager();

            // listen for connections
            ServerSocket server;

            // one listener per master.ip address (RFC 0008 phase 2), all bound before any accepts: one that
            // can't be bound stops the master
            List<ServerSocket> servers = bindFtpListeners(getBindIPs(),
                    Integer.parseInt(PropertyHelper.getProperty(cfg, "master.port")));
            server = servers.get(0);

            getConnectionManager().createThreadPool();

            // Load our hostsmasks from the user manager
            getConnectionManager().refreshIPMasks();

            for (ServerSocket other : servers.subList(1, servers.size())) {
                Thread t = new Thread(() -> acceptLoop(other), "FTP listener on "
                        + InetAddressUtils.toShortString(other.getInetAddress()) + ":" + other.getLocalPort());
                t.setDaemon(true);
                t.start();
            }
            acceptLoop(server);
            logger.error("Reached the end of 'main' thread");

            // catches subclasses of Error and Exception
        } catch (Throwable th) {
            th.printStackTrace();
            logger.error("", th);
            System.exit(1);
        }
    }

    /**
     * Binds the FTP listener: one socket per address of master.ip, all on the same port, or one socket on all
     * interfaces when master.ip is unset (as before lists existed).
     *
     * @throws IOException when an address can't be bound; the sockets already bound are closed
     */
    static List<ServerSocket> bindFtpListeners(BindAddressList addresses, int port) throws IOException {
        List<ServerSocket> servers = new ArrayList<>();
        try {
            if (addresses.isAllInterfaces()) {
                ServerSocket server = new ServerSocket(port);
                servers.add(server);
                logger.info("Listening on port {}", server.getLocalPort());
            } else {
                for (InetAddress bindIP : addresses.getAddresses()) {
                    ServerSocket server = new ServerSocket();
                    servers.add(server);
                    server.bind(new InetSocketAddress(bindIP, port));
                    logger.info("Listening on {}:{}", server.getInetAddress(), server.getLocalPort());
                }
            }
            for (ServerSocket server : servers) {
                server.setPerformancePreferences(1, 1, 0);
                server.setSoTimeout(1000); // 1 second
            }
        } catch (IOException | RuntimeException e) {
            for (ServerSocket server : servers) {
                try {
                    server.close();
                } catch (IOException ignored) {
                }
            }
            throw e;
        }
        return servers;
    }

    private static void acceptLoop(ServerSocket server) {
        while (true) {
            Socket sock;
            try {
                sock = server.accept();
            } catch (SocketTimeoutException e) {
                continue;
            } catch (Throwable e) {
                if (!acceptFailed(server, e)) {
                    System.exit(1);
                }
                continue;
            }
            startConnection(sock, getConnectionManager()::start);
        }
    }

    /** What to do with an accepted connection, see {@link #start(Socket)}. */
    @FunctionalInterface
    interface ConnectionStarter {
        void start(Socket sock) throws IOException;
    }

    /**
     * Hands an accepted connection over. Whatever goes wrong with one connection only closes that connection: an
     * exception or Error here must not end the thread of a listener, or its address would silently stop taking
     * connections.
     */
    static void startConnection(Socket sock, ConnectionStarter starter) {
        try {
            starter.start(sock);
        } catch (Throwable t) {
            logger.error("Could not start the connection from {}, closing it",
                    GlobalContext.getConfig().getHideIps() ? "<iphidden>" : sock.getRemoteSocketAddress(), t);
            try {
                sock.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * An accept() that fails on an open listener (for example when the process is out of file descriptors) is
     * logged and retried after a second: the address keeps taking connections once the cause is gone. A listener
     * that is closed can't be used again: the master stops rather than keep running with one of its master.ip
     * addresses silently lost.
     *
     * @return true to keep accepting on this listener, false when the master must stop
     */
    static boolean acceptFailed(ServerSocket server, Throwable e) {
        String where = InetAddressUtils.toShortString(server.getInetAddress()) + ":" + server.getLocalPort();
        if (server.isClosed()) {
            logger.fatal("The FTP listener on {} is closed and can't accept connections any more, stopping the"
                    + " master", where, e);
            return false;
        }
        logger.error("Error while accepting a new connection on {}, retrying in 1 second", where, e);
        try {
            Thread.sleep(1000);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
        return true;
    }

    public static GlobalContext getGlobalContext() {
        return GlobalContext.getGlobalContext();
    }

    private int getMaxConnections() {
        return GlobalContext.getConfig().getMaxUsersTotal() + GlobalContext.getConfig().getMaxUsersExempt();
    }

    public void createThreadPool() {
        _pool = new ThreadPoolExecutor(getMaxConnections(), getMaxConnections(), Long.MAX_VALUE, TimeUnit.NANOSECONDS,
                new SynchronousQueue<>(), new ConnectionThreadFactory(), new ThreadPoolExecutor.AbortPolicy());
        _pool.allowCoreThreadTimeOut(false);
        _pool.prestartAllCoreThreads();
    }

    public void dumpThreadPool() {
        logger.debug("Active threads: {} / Completed Tasks: {}", _pool.getActiveCount(), _pool.getCompletedTaskCount());
        logger.debug("Pool information - Min # of threads: {} / Max: {}", _pool.getCorePoolSize(), _pool.getMaximumPoolSize());
        logger.debug("Current # of threads: {}", _pool.getPoolSize());
    }

    public FtpReply canLogin(BaseFtpConnection baseConnection, User user) {
        int count = GlobalContext.getConfig().getMaxUsersTotal();

        if (GlobalContext.getConfig().isLoginExempt(user)) {
            count += GlobalContext.getConfig().getMaxUsersExempt();
        }

        // not >= because baseConn is already included
        if (_conns.size() > count) {
            return new FtpReply(550, "The site is full, try again later.");
        }

        FtpReply limitReached = checkLoginLimits(baseConnection, user);
        if (limitReached != null) {
            return limitReached;
        }

        Date banTime = user.getKeyedMap().getObject(UserManagement.BANTIME, new Date());
        if (banTime.getTime() > System.currentTimeMillis()) {
            return new FtpReply(530, "Sorry you are banned until " + banTime + "! (" + user.getKeyedMap().getObjectString(UserManagement.BANREASON) + ")");
        }

        if (!baseConnection.isSecure() && GlobalContext.getConfig().checkPermission("userrejectinsecure", user)) {
            return new FtpReply(530, "USE SECURE CONNECTION");
        } else if (baseConnection.isSecure() && GlobalContext.getConfig().checkPermission("userrejectsecure", user)) {
            return new FtpReply(530, "USE INSECURE CONNECTION");
        }

        return null; // everything passed
    }

    /**
     * Logs the user of the connection in, unless the user has reached max_logins or max_logins_ip. The limits are
     * checked at USER too, but there only logins that are complete count: with several connections between USER and
     * PASS all of them would pass. Synchronized, so that each login sees the ones before it.
     *
     * @return null when the connection is logged in, otherwise the reply refusing it
     */
    public synchronized FtpReply completeLogin(BaseFtpConnection baseConnection, User user) {
        FtpReply limitReached = checkLoginLimits(baseConnection, user);
        if (limitReached == null) {
            baseConnection.setAuthenticated(true);
        }
        return limitReached;
    }

    /**
     * @return the reply refusing the user, or null when the other connections leave room for this one
     */
    private FtpReply checkLoginLimits(BaseFtpConnection baseConnection, User user) {
        int userCount = 0;
        int ipCount = 0;

        for (BaseFtpConnection tempConnection : _conns) {
            if (tempConnection == baseConnection) {
                continue;
            }
            try {
                if (tempConnection.getUser().getName().equals(user.getName())) {
                    userCount++;
                    if (tempConnection.getClientAddress().equals(baseConnection.getClientAddress())) {
                        ipCount++;
                    }
                }

            } catch (NoSuchUserException ex) {
                // not logged in (yet)
            }
        }

        int maxLogins = user.getKeyedMap().getObjectInteger(UserManagement.MAXLOGINS);
        if (maxLogins > 0) {
            if (maxLogins <= userCount) {
                return new FtpReply(530, "Sorry, your account is restricted to " + maxLogins + " simultaneous logins.");
            }
        }

        int maxLoginsIP = user.getKeyedMap().getObjectInteger(UserManagement.MAXLOGINSIP);
        if (maxLoginsIP > 0) {
            if (maxLoginsIP <= ipCount) {
                return new FtpReply(530, "Sorry, your maximum number of connections from this IP (" + maxLoginsIP + ") has been reached.");
            }
        }

        return null;
    }

    private void initCommandManager() {
        if (_commandManager == null) {
            _commandManager = getGlobalContext().createCommandManager();
            if (_commandManager != null) {
                _commandManager.initialize(getCommands(), themeDir);
            }
        }
    }

    public CommandManagerInterface getCommandManager() {
        return _commandManager;
    }

    /**
     * returns a {@code Collection} of current connections
     */
    public List<BaseFtpConnection> getConnections() {
        return new ArrayList<>(_conns);
    }

    public void remove(BaseFtpConnection conn) {
        if (!_conns.remove(conn)) {
            throw new RuntimeException("connections.remove() returned false.");
        }
    }

    public void shutdownPrivate(String message) {
        for (BaseFtpConnection conn : getConnections()) {
            conn.stop(message);
        }
    }

    /**
     * Refreshes the ip masks we check on new connections
     */
    public void refreshIPMasks() {
        List<HostMaskCollection> hostmasks = new ArrayList<>();
        for (User u : GlobalContext.getGlobalContext().getUserManager().getAllUsers()) {
            // Skip if user is deleted
            if (!u.isDeleted()) {
                hostmasks.add(u.getHostMaskCollection());
            }
        }
        _hostmasks = hostmasks;
    }

    public void start(Socket sock) throws IOException {
        if (getGlobalContext().isShutdown()) {
            new PrintWriter(sock.getOutputStream()).println("421 " + getGlobalContext().getShutdownMessage());
            sock.close();
            return;
        }

        /*
         * TODO: Reserved for Implicit SSL:
         * SSLSocket sslSock = (SSLSocket) sock;
         * logger.debug("[{}] Enabled ciphers for this new connection are as follows: '{}'",
         *           sslSock.getRemoteSocketAddress(), Arrays.toString(sslSock.getEnabledCipherSuites()));
         * logger.debug("[{}] Enabled protocols for this new connection are as follows: '{}'",
         *           sslSock.getRemoteSocketAddress(), Arrays.toString(sslSock.getEnabledProtocols()));
         * sslSock.setUseClientMode(false);
         * sslSock.startHandshake();
         * sock = sslSock;
         */

        // Check hostmasks before we move further unless we expect a bouncer to connect (which is handled during doIDNT)
        List<HostMask> masks = new ArrayList<>();
        boolean bouncer_allowed = GlobalContext.getConfig().getBouncerIps().contains(sock.getInetAddress());
        if (!bouncer_allowed) {
            // Get a list of masks that match the client IP
            // NOTE: Ident is handled later as it could introduce a timeout during accept() which is not acceptable
            for (HostMaskCollection hostmasks : _hostmasks) {
                masks.addAll(hostmasks.getMatchingMasks(sock));
            }

            // If we have 0 matched hostmasks handle it quickly
            if (masks.size() < 1) {
                logger.warn("Closing connecting as it is not allowed based on existing hostmasks");
                sock.close();
                return;
            }
        }

        // Initialize a new BaseFtpConnection
        BaseFtpConnection conn = new BaseFtpConnection(sock);

        // Register the hostmasks
        conn.setObject(BaseFtpConnection.HOSTMASKS, masks);
        conn.setObject(BaseFtpConnection.BOUNCERALLOWED, bouncer_allowed);

        execute(conn, _pool);
    }

    /** Registers the connection and starts it in the pool. One that can't be started is not left registered. */
    void execute(BaseFtpConnection conn, Executor pool) {
        _conns.add(conn);
        try {
            pool.execute(conn);
        } catch (RejectedExecutionException e) {
            logger.warn("The pool rejected to start connection, closing");
            conn.printOutput(new FtpReply(421, "Connection closing"));
            conn.shutdownSocket();
            _conns.remove(conn);
        } catch (RuntimeException | Error e) {
            // no thread could be started for example: it would count as a connected user until a restart
            _conns.remove(conn);
            throw e;
        }
    }

    /**
     * Handles the load of the FTP Commands.
     * Firstly, it checks if {@code config/commands/ftp/*.conf} exists, if not it halts the daemon.
     * After that it read the file and create a list of the existing commands.
     */
    private void loadCommands() {
        _cmds = GlobalContext.loadCommandConfig(cmdConf);
    }

    /**
     * The HashMap should look like this:
     * Key -> Value
     * "AUTH" -> Properties Object for AUTH
     * "LIST" -> Properties Object for LIST
     *
     * @return Mapping of command (string) to properties
     */
    public HashMap<String, Properties> getCommands() {
        return _cmds;
    }

    @EventSubscriber
    public void onReloadEvent(ReloadEvent event) {
        logger.info("Reloading " + cmdConf);
        loadCommands();
        _commandManager.initialize(getCommands(), themeDir);
        for (BaseFtpConnection conn : getConnections()) {
            conn.setCommands(getCommands());
        }
    }
}


