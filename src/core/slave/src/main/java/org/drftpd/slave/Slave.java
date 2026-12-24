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
package org.drftpd.slave;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.exceptions.SSLServiceException;
import org.drftpd.common.network.DataTlsPeerCheck;
import org.drftpd.common.network.SSLGetContext;
import org.drftpd.common.network.SharedTlsKey;
import org.drftpd.common.network.SSLService;
import org.drftpd.common.network.TlsConfiguration;
import org.drftpd.common.slave.SystemInfo;
import org.drftpd.common.network.InetAddressUtils;
import org.drftpd.common.util.BindAddressList;

import org.drftpd.common.exceptions.AsyncResponseException;
import org.drftpd.common.exceptions.SSLUnavailableException;
import org.drftpd.common.io.PermissionDeniedException;
import org.drftpd.common.io.PhysicalFile;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.common.slave.DiskStatus;
import org.drftpd.common.slave.TransferIndex;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.common.util.Version;
import org.drftpd.common.util.PortRange;
import org.drftpd.common.util.PropertyHelper;
import org.drftpd.common.util.SSLConfigParser;
import org.drftpd.slave.diskselection.DiskSelectionInterface;
import org.drftpd.slave.exceptions.FileExistsException;
import org.drftpd.slave.network.AsyncResponseDiskStatus;
import org.drftpd.slave.network.MasterStreamFilter;
import org.drftpd.slave.network.AsyncResponseTransferStatus;
import org.drftpd.slave.network.Transfer;
import org.drftpd.slave.protocol.SlaveProtocolCentral;
import org.drftpd.slave.vfs.Root;
import org.drftpd.slave.vfs.RootCollection;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import java.io.*;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.NoSuchFileException;
import java.security.GeneralSecurityException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;

/**
 * @author mog
 * @author zubov
 * @version $Id$
 */
public class Slave {

    public static final boolean isWindows = System.getProperty("os.name").startsWith("Windows");
    /** On Windows a refused move is tried again this many times, this many milliseconds apart. */
    private static final int MOVE_RETRIES = 50;
    private static final long MOVE_RETRY_DELAY = 20;

    public static final String VERSION = Version.getDisplay();

    private static final String SETTING_PREFIX = "master.ssl.";

    private static final Logger logger = LogManager.getLogger(Slave.class);

    private static final int socketTimeout = 10000; // 10 seconds, for Socket

    private static final int actualTimeout = 60000; // one minute, evaluated on a SocketTimeout

    private int _bufferSize;

    /** Default for passive.listener.timeout.seconds: 0 = disabled, listeners never expire */
    public static final int DEFAULT_PASSIVE_LISTENER_TIMEOUT_SECONDS = 0;

    private int _passiveListenerTimeoutSeconds = DEFAULT_PASSIVE_LISTENER_TIMEOUT_SECONDS;

    private int _maxPathLength;

    private String[] _cipherSuites;

    private String[] _sslProtocols;

    private TlsConfiguration _sslConfig;

    private boolean _downloadChecksums;

    private RootCollection _roots;

    private SSLSocket _socket;

    private static final Object SHUTDOWN_LOCK = new Object();

    private ObjectInputStream _sin;

    private MasterStreamFilter _sinFilter;

    private ObjectOutputStream _sout;

    private Map<TransferIndex, Transfer> _transfers;

    private boolean _uploadChecksums;

    private PortRange _portRange;

    private int _timeout;

    private SlaveProtocolCentral _central;

    private DiskSelectionInterface _diskSelection = null;

    private boolean _ignorePartialRemerge;

    /** slave.conf settings of the threaded remerge, no longer read */
    static final List<String> OBSOLETE_REMERGE_SETTINGS = List.of("threadedremerge", "threadedthreads",
            "rootCollectionThreads", "concurrent.root.iteration");

    private final InetAddress _bindIP;

    /** bind.master.ip (default bind.ip): the source address of the link to the master */
    private final BindAddressList _masterBindIPs;

    /** bind.data.ip (default bind.ip): the passive listeners and the active connections to clients */
    private final BindAddressList _dataBindIPs;

    private boolean _online;

    private Properties _cfg;

    private volatile boolean _sslContextFailureLogged;

    /** ssl.data.*: the check of the other site's certificate on TLS data connections (SSCN ON / CPSV) */
    private final TrustManager _dataPeerCheck;

    public Slave(Properties p) throws IOException, SSLUnavailableException {
        _cfg = p;
        // bind.ip is the default of bind.master.ip (the master link) and bind.data.ip (the PASV listeners and the
        // active connections): a value that is set but invalid stops the slave instead of using every interface
        BindAddressList bindIPs = resolveBindIPs(p);
        _bindIP = bindIPs.first();
        _masterBindIPs = resolveRoleBindIPs(p, "bind.master.ip", bindIPs, "the link to the master");
        _dataBindIPs = resolveRoleBindIPs(p, "bind.data.ip", bindIPs, "the data connections");
        String mixed = mixedFamilyDataWarning(_dataBindIPs);
        if (mixed != null) {
            logger.warn(mixed);
        }
        // the TLS data connections are set up on the first transfer: read the ssl.data.* keys and CA files now, so
        // that a bad value stops the slave at startup instead of failing every transfer later
        _dataPeerCheck = DataTlsPeerCheck.fromConfig(p, null, "slave.conf");
        try {
            _sslConfig = TlsConfiguration.load(SETTING_PREFIX, p);
            SSLService.getSSLService().registerSSLConfiguration(SETTING_PREFIX, _sslConfig);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        logger.info("Master connection SSL/TLS initialized as: {}", _sslConfig.toString());
        if (SSLService.isCertificateVerificationDisabled(_sslConfig)) {
            logger.warn("master.ssl.verification_mode is none: the slave does not check the TLS certificate of the "
                    + "master. See master.ssl.verification_mode in slave.conf.dist to check it");
        }
        String masterHost = PropertyHelper.getProperty(p, "master.host");
        int masterPort;
        try {
            masterPort = Integer.parseInt(PropertyHelper.getProperty(p, "master.bindport"));
        } catch(NumberFormatException e) {
            logger.error("Unable to parse port from configuration", e);
            throw new RuntimeException(e);
        }
        InetSocketAddress masterIsa = new InetSocketAddress(masterHost, masterPort);

        // Whatever interface the slave uses to connect to the master, is the
        // interface that the master will report to clients requesting PASV
        // transfers from this slave, unless pasv_addr is set on the master for this
        // slave
        String slaveName = PropertyHelper.getProperty(p, "slave.name");

        _timeout = Integer.parseInt(PropertyHelper.getProperty(p, "slave.timeout", String.valueOf(actualTimeout)));

        _uploadChecksums = p.getProperty("enableuploadchecksums", "true").equals("true");
        _downloadChecksums = p.getProperty("enabledownloadchecksums", "true").equals("true");
        _bufferSize = Integer.parseInt(p.getProperty("bufferSize", "0"));
        _maxPathLength = Integer.parseInt(p.getProperty("maxPathLength", "4096"));

        _roots = getDefaultRootBasket();
        loadDiskSelection(p);

        _transfers = new ConcurrentHashMap<TransferIndex, Transfer>();
        _passiveListenerTimeoutSeconds = parsePassiveListenerTimeout(p.getProperty("passive.listener.timeout.seconds"));

        try {
            int minport = Integer.parseInt(p.getProperty("slave.portfrom"));
            int maxport = Integer.parseInt(p.getProperty("slave.portto"));
            _portRange = new PortRange(minport, maxport, _bufferSize);
        } catch (NumberFormatException e) {
            logger.warn("Unable to read port range from config, falling back to default random port range " +
                    "specified by the operating system");
            _portRange = new PortRange(_bufferSize);
        }

        // TLS settings for data transfers (#433), parsed the same way as master.conf.
        // The control connection to the master is configured by master.ssl.* instead.
        _sslProtocols = SSLConfigParser.parseSSLProtocols(p);
        _cipherSuites = SSLConfigParser.parseCipherSuites(p);

        _ignorePartialRemerge = p.getProperty("ignore.partialremerge", "false").equalsIgnoreCase("true");
        // the remerge walks the roots once in a single thread since 5.0: its old thread settings do nothing
        for (String obsolete : OBSOLETE_REMERGE_SETTINGS) {
            if (p.getProperty(obsolete) != null) {
                logger.warn("slave.conf: {} is no longer used and can be removed", obsolete);
            }
        }

        logger.info("Slave {} connecting to master at {}", slaveName, masterIsa);

        // Initialize this before we connect a socket
        _central = new SlaveProtocolCentral(this);

        SSLSocketFactory socketFactory;
        try {
            socketFactory = SSLService.getSSLService().sslSocketFactory(_sslConfig);
        } catch (SSLServiceException e) {
            throw new RuntimeException("Something went wrong connecting to master", e);
        }

        // the first address of bind.master.ip in the family of the master's address
        InetAddress masterLinkIP = _masterBindIPs.forPeer(masterIsa.getAddress());
        Socket plainSocket = new Socket();
        try {
            if (masterLinkIP != null) {
                try {
                    plainSocket.bind(new InetSocketAddress(masterLinkIP, 0));
                } catch (IOException e) {
                    throw new IOException("Unable to bind to ["+masterLinkIP+":0]", e);
                }
            }

            plainSocket.setSoTimeout(socketTimeout);
            // Small commands and replies go both ways on this connection, often from several threads at once:
            // don't let Nagle's algorithm hold a reply back until the previous message is acknowledged
            plainSocket.setTcpNoDelay(true);
            plainSocket.connect(masterIsa);
            // TLS on top of the connection, for master.host as written in slave.conf: with
            // master.ssl.verification_mode=full the certificate of the master must be valid for it
            // (it is also sent as SNI when it is a host name)
            _socket = (SSLSocket) socketFactory.createSocket(plainSocket, masterHost, masterPort, true);
        } catch (IOException e) {
            plainSocket.close();
            throw e;
        }
        _socket.setUseClientMode(true);

        logger.debug("[{}] Enabled ciphers for this new connection are as follows: '{}'", _socket.getRemoteSocketAddress(), Arrays.toString(_socket.getEnabledCipherSuites()));
        logger.debug("[{}] Enabled protocols for this new connection are as follows: '{}'", _socket.getRemoteSocketAddress(), Arrays.toString(_socket.getEnabledProtocols()));

        try {
            _socket.startHandshake();
        } catch (SSLHandshakeException e) {
            throw new SSLUnavailableException("Handshake failure, maybe master isn't SSL ready or SSL is disabled"
                    + " (" + e.getMessage() + ")", e);
        }
        // Compares with the slave's keystore as well, so it works even when the master asks for no certificate
        SharedTlsKey.checkSlaveSide(_socket, _sslConfig::createKeyManager,
                message -> logger.warn(message), (message, e) -> logger.debug(message, e));

        _sout = new ObjectOutputStream(new BufferedOutputStream(_socket.getOutputStream()));
        _sout.flush();
        _sin = new ObjectInputStream(new BufferedInputStream(_socket.getInputStream()));
        // Only the classes of the master/slave protocol, nothing else is built from what the master sends
        _sinFilter = MasterStreamFilter.install(_sin);

        _sout.writeObject(slaveName);
        _sout.flush();
        _sout.reset();
    }

    public Properties getConfig() {
        return _cfg;
    }

    public static void main(String... args) {
        try {
            Slave.boot();
        }
        catch (Throwable th) {
            th.printStackTrace();
            logger.fatal("", th);
            System.exit(1);
        }
    }

    public static void boot() throws Exception {
        System.out.println(VERSION + " Slave starting.");
        System.out.println("https://github.com/drftpd-ng/drftpd");
        System.out.println("Further logging will be done using (mostly) log4j, check logs/");
        Thread.currentThread().setName("Slave Main Thread");
        // the CPU load needs a first sample to report a meaningful value later on
        SystemInfo.primeCpuLoad();

        Properties p = ConfigLoader.loadConfig("slave.conf");
        Slave s = new Slave(p);

        // Register to master
        s.getProtocolCentral().handshakeWithMaster();

        try {
            s.sendResponse(new AsyncResponseDiskStatus(s.getDiskStatus()));
        } catch (Throwable t) {
            throw new RuntimeException("Error, check config on master for this slave", t);
        }
        s.setOnline(true);
        try {
            s.listenForCommands();
        } catch (IOException e) {
            throw new RuntimeException("Fatal IOException during main boot() process, Slave stopping", e);
        } catch (Exception e) {
            throw new RuntimeException("Fatal Exception during main boot() process, Slave stopping", e);
        } finally {
            s.shutdown();
        }
    }

    private void loadDiskSelection(Properties cfg) {
        String desiredDs = PropertyHelper.getProperty(cfg, "diskselection");
        try {
            Class<?> aClass = Class.forName(desiredDs);
            _diskSelection = (DiskSelectionInterface) aClass.getConstructor(Slave.class).newInstance(this);
        } catch (Exception e) {
            throw new RuntimeException("Cannot create instance of diskselection, check 'diskselection' in the configuration file", e);
        }
    }

    public DiskSelectionInterface getDiskSelection() {
        return _diskSelection;
    }

    private RootCollection getDefaultRootBasket() throws IOException {
        ArrayList<Root> roots = new ArrayList<>();

        for (int i = 1; true; i++) {
            String rootString = _cfg.getProperty("slave.root." + i);

            if (rootString == null) {
                break;
            }

            logger.info("slave.root.{}: {}", i, rootString);
            roots.add(new Root(rootString));
        }

        return new RootCollection(this, roots);
    }

    /**
     * Closes the connection to the master. The master's SHUTDOWN command and the main thread (whose read
     * fails once the connection is closed) both call this, at the same time, so the closing is done under
     * one lock: the second caller finds everything closed already. Static, not per instance: there is one
     * Slave per JVM, and tests build a Slave without running its constructor.
     */
    public void shutdown() {
        synchronized (SHUTDOWN_LOCK) {
            closeMasterConnection();
        }
    }

    private void closeMasterConnection() {
        logger.warn("Shutdown() called");
        if (_sin != null) {
            logger.warn("Closing _sin");
            try {
                _sin.close();
            } catch (IOException ignored) {
            }
            _sin = null;
        }
        if (_sout != null) {
            logger.warn("Closing _sout");
            try {
                _sout.flush();
                _sout.close();
            } catch (IOException ignored) {
            }
            _sout = null;
        }
        if (_socket != null) {
            logger.warn("Closing _socket");
            try {
                _socket.close();
            } catch (IOException ignored) {
            }
            _socket = null;
        }
        setOnline(false);
    }

    public boolean isOnline() {
        return _online;
    }

    public void setOnline(boolean online) {
        logger.info("Setting slave status online to: "+online);
        _online = online;
    }

    /**
     * @param value the raw passive.listener.timeout.seconds value, may be null
     * @return the timeout in seconds (30..3600), or 0 (disabled) when the value is missing, blank, 0,
     * not a number or outside 30..3600. An invalid value never enables expiry.
     */
    static int parsePassiveListenerTimeout(String value) {
        if (value == null || value.trim().isEmpty()) {
            return 0;
        }
        try {
            int seconds = Integer.parseInt(value.trim());
            if (seconds == 0) {
                return 0;
            }
            if (seconds >= 30 && seconds <= 3600) {
                return seconds;
            }
        } catch (NumberFormatException ignored) {
            // reported below
        }
        logger.warn("Invalid passive.listener.timeout.seconds '{}' (0 or 30..3600), passive listener expiry disabled",
                value);
        return 0;
    }

    /** Seconds an unused passive listener (PASV without STOR/RETR) is kept before it is released, 0 = never. */
    public int getPassiveListenerTimeoutSeconds() {
        return _passiveListenerTimeoutSeconds;
    }

    public void addTransfer(Transfer transfer) {
        _transfers.put(transfer.getTransferIndex(), transfer);
    }

    public long checkSum(String path) throws IOException {
        return checkSum(_roots.getFile(path));
    }

    public long checkSum(PhysicalFile file) throws IOException {
        logger.debug("Checksumming: {}", file.getPath());

        CRC32 crc32 = new CRC32();
        try (CheckedInputStream in = new CheckedInputStream(new BufferedInputStream(new FileInputStream(file)), crc32)) {
            byte[] buf = new byte[16384];
            while (true) {
                if (in.read(buf) == -1) {
                    break;
                }
            }
            return crc32.getValue();
        }
    }

    public void delete(String path) throws IOException {
        // now deletes files as well as directories, recursive!
        Collection<Root> files;
        try {
            files = _roots.getMultipleRootsForFile(path);
        } catch (FileNotFoundException e) {
            // all is good, it's already gone
            return;
        }

        for (Iterator<Root> iter = files.iterator(); iter.hasNext(); ) {
            Root root = iter.next();
            PhysicalFile file = root.getFile(path);

            if (!file.exists()) {
                iter.remove();
                continue;
                // should never occur
            }

            if (file.isDirectory()) {
                if (!file.deleteRecursive()) {
                    throw new PermissionDeniedException("delete failed on " + path);
                }
                logger.info("DELETEDIR: {}", path);
            } else if (file.isFile()) {
                Path physicalPath = Path.of(file.getPath());
                File dir = physicalPath.toFile();
                logger.info("DELETE: {}, rmfile: {}", path, physicalPath);
                try {
                    Files.delete(physicalPath);
                } catch (NoSuchFileException e) {
                    logger.error("Trying to delete file, but caught NoSuchFileException. BUG?", e);
                } catch (DirectoryNotEmptyException e) {
                    logger.error("Trying to delete file, but caught DirectoryNotEmptyException. BUG?", e);
                } catch (IOException e) {
                    // Sometimes we hit OS cache issues, so lets wait 0.1 seconds to see if that solves it.
                    // If the file exists after this we bail
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ignored) {}

                    if (file.exists()) {
                        logger.error("Delete of {} failed", physicalPath, e);
                        throw new PermissionDeniedException("delete failed on " + path);
                    }
                }

                String[] dirList = dir.list();

                // If the parent directory is empty, then loop to delete it along with empty
                // parents
                while ((dirList != null) && (dirList.length == 0)) {
                    // Stop at the root
                    if (dir.getPath().length() <= root.getPath().length()) {
                        break;
                    }

                    // Get the parent dir
                    java.io.File tmpFile = dir.getParentFile();

                    try {
                        if (Files.deleteIfExists(dir.toPath())) {
                            logger.info("Dir empty, rmdir: {}", dir.getPath());
                        } else {
                            logger.info("dir was empty, but doesn't exist anymore, that is fine {}", dir.getPath());
                        }
                    } catch (DirectoryNotEmptyException dnee) {
                        logger.info("dir was not empty, that is fine, we keep {}", dir.getPath());
                        break;
                    }

                    // If the parent dir doesn't exist, break the loop
                    if (tmpFile == null) {
                        break;
                    }

                    // Rearm the loop on the parent dir
                    dir = new PhysicalFile(tmpFile);
                    dirList = dir.list();
                }
            }
        }
    }

    public int getBufferSize() {
        return _bufferSize;
    }

    public int getMaxPathLength() {
        return _maxPathLength;
    }

    public boolean getDownloadChecksums() {
        return _downloadChecksums;
    }

    public RootCollection getRoots() {
        return _roots;
    }

    public DiskStatus getDiskStatus() {
        return new DiskStatus(_roots.getTotalDiskSpaceAvailable(), _roots.getTotalDiskSpaceCapacity());
    }

    public Transfer getTransfer(TransferIndex index) {
        return _transfers.get(index);
    }

    public boolean getUploadChecksums() {
        return _uploadChecksums;
    }

    private AsyncResponse handleCommand(AsyncCommandArgument ac) {
        return _central.handleCommand(ac);
    }

    private void listenForCommands() throws IOException {
        long lastCommandReceived = System.currentTimeMillis();
        while (true) {
            AsyncCommandArgument ac;

            try {
                ac = (AsyncCommandArgument) readFromMaster();

                if (ac == null) {
                    continue;
                }
                lastCommandReceived = System.currentTimeMillis();
            } catch (ClassNotFoundException e) {
                throw new RuntimeException(e);
            } catch (EOFException e) {
                throw new RuntimeException("Lost connection to the master, may have been kicked offline", e);
            } catch (SocketTimeoutException e) {
                // if no communication for slave.timeout (_timeout) time, than
                // connection to the master is dead or there is a configuration
                // error
                long millisSinceLastCommand = System.currentTimeMillis() - lastCommandReceived;
                if (_timeout < millisSinceLastCommand) {
                    String message = String.format("Slave is going offline as it hasn't received any communication from the master in %d milliseconds", millisSinceLastCommand);
                    logger.error(message, e);
                    throw new RuntimeException(message, e);
                }
                continue;
            }

            logger.debug("Slave fetched {}", ac);
            class AsyncCommandHandler implements Runnable {
                private final AsyncCommandArgument _command;

                public AsyncCommandHandler(AsyncCommandArgument command) {
                    _command = command;
                }

                public void run() {
                    try {
                        sendResponse(handleCommand(_command));
                    } catch (Throwable e) {
                        sendResponse(new AsyncResponseException(_command.getIndex(), e));
                    }
                }
            }
            Thread t = new Thread(new AsyncCommandHandler(ac));
            t.setName("AsyncCommandHandler - " + ac.getClass());
            t.start();
        }
    }

    public void removeTransfer(Transfer transfer) {
        if (_transfers.remove(transfer.getTransferIndex()) == null) {
            throw new IllegalStateException();
        }
    }

    /**
     * Rename a location on the (slave) local file system from A to B
     * If the destination already exists (leftovers the master does not track) the two are merged:
     * directories are merged recursively, a colliding file is replaced by the source file, and an entry of
     * the other type (file vs directory) is moved aside to *.drftpd-conflict-*, so the source always ends up
     * at the destination and the slave stays connected.
     * Genuine I/O failures (failed move, failed mkdirs) are still thrown.
     * @param from The source location we need to rename from
     * @param toDirPath The destination parent path to rename/move too
     * @param toName The destination name under parent to rename/move too
     * @throws IOException if any I/O related issue has arisen throw it
     */
    public void rename(String from, String toDirPath, String toName) throws IOException {
        // The master only tracks the source, so an entry at the destination in a root that holds no part of the
        // source is an untracked leftover that would end up duplicated next to the renamed entry
        List<File> rootDirs = new ArrayList<>();
        for (Iterator<Root> it = _roots.iterator(); it.hasNext(); ) {
            rootDirs.add(it.next().getFile());
        }
        if (!(isWindows && from.equalsIgnoreCase(toDirPath + "/" + toName))) {
            moveLeftoversAside(rootDirs, from, toDirPath + "/" + toName);
        }

        for (Iterator<Root> rootItems = _roots.iterator(); rootItems.hasNext(); ) {
            Root root = rootItems.next();

            File fromfile = root.getFile(from);

            if (!fromfile.exists()) {
                logger.debug("rename(), from ["+fromfile.getPath()+"] not found in root ["+root.getPath()+"], skipping");
                continue;
            }

            File toDir = root.getFile(toDirPath);
            File tofile = new File(toDir.getPath() + File.separator + toName);

            if (!toDir.exists() && !toDir.mkdirs()) {
                throw new PermissionDeniedException(
                        "renameTo(" + fromfile + ", " + tofile + ") failed to create destination folder");
            }

            // Handle windows case insensitivity
            if (isWindows) {
                // We check full path as we can still move to a different path and case if needed - TODO: verify
                if (fromfile.getPath().equalsIgnoreCase(tofile.getPath())) {
                    logger.debug("rename(), found from ["+fromfile.getPath()+"] to match ["+tofile.getPath()+"]. " +
                            "However we seem to have a case difference, ignoring (on Windows)");
                    continue;
                }
            }

            int setAside = mergeInto(fromfile, tofile);
            if (setAside > 0) {
                logger.warn("rename(), [{}] -> [{}] moved {} untracked entries aside (*.drftpd-conflict-*), " +
                        "nothing was deleted", fromfile.getPath(), tofile.getPath(), setAside);
            }
        }
    }

    /**
     * Moves from to to. If to does not exist this is a plain move. If it does, the two are merged:
     * <ul>
     * <li>directory into directory: every child is merged recursively, afterwards the source directory is
     * removed if it is empty;</li>
     * <li>file (or symbolic link) onto file or link: the destination is replaced by the source;</li>
     * <li>file vs directory: the destination is moved aside to {@code <name>.drftpd-conflict-<time>} and the
     * source is moved in.</li>
     * </ul>
     * The source is always the copy the master tracks (the master refuses renames onto inodes it knows about,
     * or deletes the target first when it merges), so whatever is in the way is an untracked leftover. Moving
     * it aside instead of deleting it keeps the data, and always moving the source in means the master's view
     * is right afterwards: it may delete the old source path later, which must not remove the only copy.
     * A source that has disappeared meanwhile is skipped, so a half-done merge can simply be run again.
     *
     * @param from the existing source file or directory
     * @param to the destination, which may or may not exist
     * @return the number of untracked destination entries that were moved aside
     * @throws IOException if a move or a directory listing fails
     */
    static int mergeInto(File from, File to) throws IOException {
        // Symbolic links are never followed: a link is moved or replaced as an entry of its own, so merging
        // can't reach into (and move files out of) whatever the link points to
        if (!Files.exists(from.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            logger.warn("rename(), source [{}] no longer exists, skipping", from.getPath());
            return 0;
        }
        if (!Files.exists(to.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            move(from, to, false);
            return 0;
        }
        boolean fromDir = Files.isDirectory(from.toPath(), LinkOption.NOFOLLOW_LINKS);
        boolean toDir = Files.isDirectory(to.toPath(), LinkOption.NOFOLLOW_LINKS);
        if (fromDir && toDir) {
            File[] children = from.listFiles();
            if (children == null) {
                throw new PermissionDeniedException("Unable to list directory " + from);
            }
            int setAside = 0;
            for (File child : children) {
                setAside += mergeInto(child, new File(to, child.getName()));
            }
            try {
                Files.deleteIfExists(from.toPath());
            } catch (DirectoryNotEmptyException e) {
                // something was added to the old path meanwhile (an upload for example), leave it
                logger.warn("rename(), [{}] is not empty after merging into [{}], leaving it", from.getPath(), to.getPath());
            }
            return setAside;
        }
        if (!fromDir && !toDir) {
            logger.warn("rename(), replacing existing file [{}] ({} bytes) with [{}] ({} bytes)",
                    to.getPath(), to.length(), from.getPath(), from.length());
            move(from, to, true);
            return 0;
        }
        File aside = conflictName(to);
        logger.warn("rename(), [{}] ({}) is in the way of [{}] ({}), moving it aside to [{}]",
                to.getPath(), toDir ? "directory" : "file", from.getPath(), fromDir ? "directory" : "file",
                aside.getPath());
        move(to, aside, false);
        move(from, to, false);
        return 1;
    }

    /**
     * Moves untracked leftovers for the destination of a rename aside in the roots other than the source's.
     * In every root that holds no part of the source, an entry at the destination path is renamed (within its
     * own root, so nothing is copied or deleted) to {@code <name>.drftpd-conflict-<time>}. A root that does hold
     * part of the source is skipped: its own {@link #mergeInto(File, File)} deals with the destination there.
     * Nothing is done when no root holds the source, because then the rename has already been carried out.
     *
     * @param rootDirs the root directories of the slave
     * @param fromPath the source path relative to a root
     * @param toPath the destination path relative to a root
     * @return the number of leftovers that were moved aside
     * @throws IOException if a move fails
     */
    static int moveLeftoversAside(List<File> rootDirs, String fromPath, String toPath) throws IOException {
        // If no root holds the source, the rename was already done (the master replays a rename when the
        // reply got lost): what is at the destination is then the tracked data, not a leftover
        boolean sourceFound = false;
        for (File rootDir : rootDirs) {
            if (Files.exists(new File(rootDir, fromPath).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                sourceFound = true;
                break;
            }
        }
        if (!sourceFound) {
            return 0;
        }
        int setAside = 0;
        for (File rootDir : rootDirs) {
            File fromFile = new File(rootDir, fromPath);
            if (Files.exists(fromFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            File toFile = new File(rootDir, toPath);
            if (!Files.exists(toFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            File aside = conflictName(toFile);
            logger.warn("rename(), untracked [{}] in root [{}] is also a destination of [{}], moving it aside to [{}]",
                    toFile.getPath(), rootDir.getPath(), fromPath, aside.getPath());
            move(toFile, aside, false);
            setAside++;
        }
        return setAside;
    }

    private static File conflictName(File to) {
        String base = to.getName() + ".drftpd-conflict-" + System.currentTimeMillis();
        File aside = new File(to.getParentFile(), base);
        for (int i = 1; Files.exists(aside.toPath(), LinkOption.NOFOLLOW_LINKS); i++) {
            aside = new File(to.getParentFile(), base + "-" + i);
        }
        return aside;
    }

    /**
     * Moves a file or directory, as an atomic rename where the file system allows it (this also replaces an
     * existing file). Otherwise, for example across a mount point inside a root, it falls back to a plain move.
     * <p>
     * Windows refuses to rename an open file, or a directory with an open file in it. Files are often open for a few milliseconds
     * only (a sample being read, a virus scanner), so the move is tried again for about one second there.
     */
    private static void move(File from, File to, boolean replace) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try {
                moveOnce(from, to, replace);
                return;
            } catch (IOException e) {
                if (!isWindows || !isInUse(e) || attempt == MOVE_RETRIES || !waitBeforeRetry()) {
                    throw moveFailed(from, to, e);
                }
            }
        }
    }

    /**
     * What Windows says when something has the file open: access denied for a directory with an open file in it, a
     * sharing violation, which has no exception class of its own, for the open file itself.
     */
    private static boolean isInUse(IOException e) {
        return e instanceof AccessDeniedException || e.getClass() == FileSystemException.class;
    }

    private static boolean waitBeforeRetry() {
        try {
            Thread.sleep(MOVE_RETRY_DELAY);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static PermissionDeniedException moveFailed(File from, File to, IOException e) {
        PermissionDeniedException pde = new PermissionDeniedException("renameTo(" + from + ", " + to + ") failed: " + e);
        pde.initCause(e);
        return pde;
    }

    private static void moveOnce(File from, File to, boolean replace) throws IOException {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            if (replace) {
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.move(from.toPath(), to.toPath());
            }
        }
    }

    public synchronized void sendResponse(AsyncResponse response) {
        if (response == null) {
            // handler doesn't return anything or it sends reply on it's own
            // (threaded for example)
            return;
        }

        try {
            _sout.writeObject(response);
            _sout.flush();
            _sout.reset();
            if (!(response instanceof AsyncResponseTransferStatus)) {
                logger.debug("Slave wrote response - {}", response);
            }

            if (response instanceof AsyncResponseException) {
                logger.debug("", ((AsyncResponseException) response).getThrowable());
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * @return The current list of Transfer objects
     */
    public ArrayList<Transfer> getTransfersList() {
        return new ArrayList<>(_transfers.values());
    }

    public String[] getCipherSuites() {
        // returns null if none are configured explicitly
        if (_cipherSuites == null) {
            return null;
        }
        return _cipherSuites;
    }

    public String[] getSSLProtocols() {
        // returns null if none are configured explicitly
        if (_sslProtocols == null) {
            return null;
        }
        return _sslProtocols;
    }

    public Map<TransferIndex, Transfer> getTransferMap() {
        return _transfers;
    }

    public SSLContext getSSLContext() {
        try {
            return SSLGetContext.getSSLContext(_cfg, _dataPeerCheck);
        } catch(GeneralSecurityException | IOException e) {
            if (!_sslContextFailureLogged) {
                _sslContextFailureLogged = true;
                logger.warn("Couldn't load SSLContext, SSL/TLS data transfers disabled - {}", e.getMessage());
                logger.debug("Couldn't load SSLContext", e);
            }
            return null;
        }
    }

    public PortRange getPortRange() {
        return _portRange;
    }

    /**
     * Reads bind.ip from slave.conf.
     *
     * @return the address to bind to, or null for all interfaces when bind.ip is unset or empty
     * @throws IllegalArgumentException when bind.ip is set but cannot be resolved; the slave refuses to start
     */
    static InetAddress resolveBindIP(Properties p) {
        return resolveBindIPs(p).first();
    }

    /**
     * Reads bind.ip from slave.conf: one address as before, or a comma-separated list (RFC 0008 phase 2).
     *
     * @return the addresses, empty for all interfaces when bind.ip is unset or empty
     * @throws IllegalArgumentException when bind.ip is set but invalid; the slave refuses to start
     */
    static BindAddressList resolveBindIPs(Properties p) {
        BindAddressList bindIPs = BindAddressList.resolve(p, "bind.ip", "slave.conf");
        logger.info("'bind.ip' is {}", bindIPs.isAllInterfaces() ? "not set, using all interfaces"
                : "'" + bindIPs.getSetting() + "', using " + bindIPs.toText());
        return bindIPs;
    }

    /**
     * Reads bind.master.ip or bind.data.ip from slave.conf. Unset or empty means bind.ip ({@code bindIPs}), as
     * before these settings existed; {@code *} means all interfaces. When the setting is given (not inherited from
     * one bind.ip address), each address is checked at startup with a test bind.
     *
     * @throws IllegalArgumentException when the setting is invalid or an address can't be bound; the slave refuses
     *                                  to start
     */
    static BindAddressList resolveRoleBindIPs(Properties p, String key, BindAddressList bindIPs, String roleName) {
        BindAddressList role = BindAddressList.resolveRole(p, key, "slave.conf", bindIPs);
        String setting = p.getProperty(key, "").trim();
        if (!setting.isEmpty() || role.isList()) {
            role.checkBindable("slave.conf");
        }
        if (setting.isEmpty()) {
            logger.info("'{}' is not set, {} use bind.ip: {}", key, roleName, role.toText());
        } else {
            logger.info("'{}' is '{}', {} use {}", key, setting, roleName, role.toText());
        }
        return role;
    }

    /**
     * The passive listeners of the slave (PASV, EPSV) bind the first address of bind.data.ip whatever the
     * family of the client, until RFC 0008 phase 3: with both families in the list, passive transfers in the
     * family of the other addresses fail.
     *
     * @return the startup warning for a bind.data.ip (or inherited bind.ip) list of both families, null otherwise
     */
    static String mixedFamilyDataWarning(BindAddressList dataBindIPs) {
        if (!dataBindIPs.hasBothFamilies()) {
            return null;
        }
        String from = dataBindIPs.getKey().equals("bind.data.ip") ? "bind.data.ip" : "bind.data.ip (unset, so "
                + dataBindIPs.getKey() + ")";
        return from + " lists IPv4 and IPv6 addresses (" + dataBindIPs.toText() + "), but the passive listeners"
                + " of the slave (PASV, EPSV) bind only the first one, "
                + InetAddressUtils.toShortString(dataBindIPs.first()) + ": passive transfers of clients of the"
                + " other family will fail. Set bind.data.ip to the addresses of one family, see UPGRADING.txt";
    }

    /** @return the addresses of bind.master.ip (or bind.ip), empty for all interfaces */
    public BindAddressList getMasterBindIPs() {
        return _masterBindIPs;
    }

    /** @return the addresses of bind.data.ip (or bind.ip), empty for all interfaces */
    public BindAddressList getDataBindIPs() {
        return _dataBindIPs;
    }

    public InetAddress getBindIP() {
        return _bindIP;
    }

    public ObjectInputStream getInputStream() {
        return _sin;
    }

    /**
     * Reads the next message from the master. Use this rather than {@link #getInputStream()}: the filter on
     * the stream limits the number of objects per message, and this is where a message starts.
     */
    public Object readFromMaster() throws IOException, ClassNotFoundException {
        return _sinFilter.readMessage(_sin);
    }

    public ObjectOutputStream getOutputStream() {
        return _sout;
    }

    public SlaveProtocolCentral getProtocolCentral() {
        return _central;
    }

    public boolean ignorePartialRemerge() {
        return _ignorePartialRemerge;
    }

}
