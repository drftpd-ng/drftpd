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
package org.drftpd.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bushe.swing.event.annotation.AnnotationProcessor;
import org.bushe.swing.event.annotation.EventSubscriber;
import org.drftpd.common.socks.Ident;
import org.drftpd.common.util.BindAddress;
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
        Master.boot();
    }

    public static Master getConnectionManager() {
        if (_master == null) {
            _master = new Master();
        }
        return _master;
    }

    /** master.ip as resolved at startup, see {@link #getBindIP()} */
    private static volatile InetAddress _bindIP;

    /** the master.ip value _bindIP was resolved from, null until it is resolved */
    private static volatile String _bindIPSetting;

    /**
     * The address of master.ip, used for the FTP listener and the master's own data connections (PASV
     * listeners and active connections), and for the slave listener (master.bindport) unless master.slave.ip
     * is set, see {@link #getSlaveBindIP()}.
     * It is resolved once, the first time it is needed (at startup), and the same address is returned
     * afterwards: a reload of master.conf does not change it, see {@link #checkBindIPOnReload(Properties)}.
     *
     * @return the address to bind to, or null for all interfaces when master.ip is unset or empty
     * @throws IllegalArgumentException when master.ip is set but cannot be resolved; the master refuses to start
     */
    public static InetAddress getBindIP() {
        if (_bindIPSetting == null) {
            synchronized (Master.class) {
                if (_bindIPSetting == null) {
                    Properties cfg = GlobalContext.getConfig().getMainProperties();
                    InetAddress bindIP = BindAddress.resolve(cfg, "master.ip", "master.conf");
                    _bindIP = bindIP;
                    _bindIPSetting = cfg.getProperty("master.ip", "").trim();
                    logger.info("'master.ip' is {}", bindIP == null ? "not set, listening on all interfaces"
                            : "'" + _bindIPSetting + "', using " + bindIP.getHostAddress());
                }
            }
        }
        return _bindIP;
    }

    /** master.slave.ip as resolved at startup, see {@link #getSlaveBindIP()} */
    private static volatile InetAddress _slaveBindIP;

    /** the master.slave.ip value _slaveBindIP was resolved from ("" when unset), null until it is resolved */
    private static volatile String _slaveBindIPSetting;

    /**
     * The address of master.slave.ip, used for the slave listener (master.bindport).
     * Unset or empty means the address of master.ip ({@link #getBindIP()}), as before this setting existed;
     * {@code *} means all interfaces. Like master.ip it is resolved once, at startup, and kept until a restart.
     *
     * @return the address to bind the slave listener to, or null for all interfaces
     * @throws IllegalArgumentException when master.slave.ip (or master.ip) is invalid, or is a list;
     *                                  the master refuses to start
     */
    public static InetAddress getSlaveBindIP() {
        if (_slaveBindIPSetting == null) {
            synchronized (Master.class) {
                if (_slaveBindIPSetting == null) {
                    InetAddress masterIP = getBindIP();
                    Properties cfg = GlobalContext.getConfig().getMainProperties();
                    InetAddress slaveBindIP = BindAddress.resolveRole(cfg, "master.slave.ip", "master.conf", masterIP);
                    _slaveBindIP = slaveBindIP;
                    _slaveBindIPSetting = cfg.getProperty("master.slave.ip", "").trim();
                    String where = slaveBindIP == null ? "all interfaces" : slaveBindIP.getHostAddress();
                    if (_slaveBindIPSetting.isEmpty()) {
                        logger.info("'master.slave.ip' is not set, the slave listener uses master.ip: {}", where);
                    } else {
                        logger.info("'master.slave.ip' is '{}', the slave listener uses {}", _slaveBindIPSetting, where);
                    }
                }
            }
        }
        return _slaveBindIP;
    }

    /**
     * Called after master.conf was read again: master.ip and master.slave.ip are only read at startup, say so
     * when one of them changed. The addresses resolved at startup stay in use.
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
        return changed;
    }

    private static boolean changedOnReload(Properties cfg, String key, String startup, InetAddress inUse) {
        if (startup == null) {
            return false;
        }
        String now = cfg.getProperty(key, "").trim();
        if (now.equals(startup)) {
            return false;
        }
        logger.warn("'{}' changed in master.conf from '{}' to '{}': this needs a restart of the master,"
                + " it keeps using {} until then", key, startup, now,
                inUse == null ? "all interfaces" : inUse.getHostAddress());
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

            InetAddress bindIP = getBindIP();
            if (bindIP != null) {
                server = new ServerSocket();
                server.bind(new InetSocketAddress(bindIP, Integer.parseInt(PropertyHelper.getProperty(cfg, "master.port"))));
                logger.info("Listening on {}:{}", server.getInetAddress(), server.getLocalPort());
            } else {
                server = new ServerSocket(Integer.parseInt(PropertyHelper.getProperty(cfg, "master.port")));
                logger.info("Listening on port {}", server.getLocalPort());
            }
            server.setPerformancePreferences(1, 1, 0);
            server.setSoTimeout(1000); // 1 second

            getConnectionManager().createThreadPool();

            // Load our hostsmasks from the user manager
            getConnectionManager().refreshIPMasks();

            while (true) {
                try {
                    getConnectionManager().start(server.accept());
                } catch(SocketTimeoutException e) {
                    // Ignore
                } catch(IOException e) {
                    logger.error("Caught IOException while accepting new connection", e);
                    break;
                }
            }
            logger.error("Reached the end of 'main' thread");

            // catches subclasses of Error and Exception
        } catch (Throwable th) {
            th.printStackTrace();
            logger.error("", th);
            System.exit(1);
        }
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

        int userCount = 0;
        int ipCount = 0;

        for (BaseFtpConnection tempConnection : _conns) {
            try {
                if (tempConnection.getUser().getName().equals(user.getName())) {
                    userCount++;
                    if (tempConnection.getClientAddress().equals(baseConnection.getClientAddress())) {
                        ipCount++;
                    }
                }

            } catch (NoSuchUserException ex) {
                // do nothing, we found our current connection, baseConnection = tempConnection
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

        _conns.add(conn);
        try {
            _pool.execute(conn);
        } catch (RejectedExecutionException e) {
            logger.warn("The pool rejected to start connection, closing");
            conn.printOutput(new FtpReply(421, "Connection closing"));
            conn.shutdownSocket();
            _conns.remove(conn);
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


