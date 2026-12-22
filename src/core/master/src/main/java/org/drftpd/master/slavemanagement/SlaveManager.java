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
import org.drftpd.common.exceptions.SSLServiceException;
import org.drftpd.common.network.SSLService;
import org.drftpd.common.network.InetAddressUtils;
import org.drftpd.common.network.SharedTlsKey;
import org.drftpd.common.util.BindAddressList;
import org.drftpd.master.Master;
import org.elasticsearch.common.ssl.SslConfiguration;
import org.elasticsearch.common.ssl.SslConfigurationLoader;

import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.protocol.AbstractIssuer;
import org.drftpd.common.util.PropertyHelper;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.cron.TimeEventInterface;
import org.drftpd.master.exceptions.FatalException;
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.exceptions.SlaveFileException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.io.JsonData;
import org.drftpd.master.network.RemoteTransfer;
import org.drftpd.master.protocol.AbstractBasicIssuer;
import org.drftpd.master.protocol.MasterProtocolCentral;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.slave.exceptions.ObjectNotFoundException;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocket;
import java.beans.XMLDecoder;
import java.io.*;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Paths;
import java.util.*;
import java.util.Map.Entry;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * @author mog
 * @version $Id$
 */
public class SlaveManager extends SslConfigurationLoader implements Runnable, TimeEventInterface {
    protected static final int actualTimeout = 60000; // one minute, evaluated

    private static final String SETTING_PREFIX = "slavemanager.ssl.";
    private static final List<String> DEFAULT_SSL_PROTOCOLS = Collections.singletonList("TLSv1.3");

    private static final Logger logger = LogManager.getLogger(SlaveManager.class.getName());
    private static final String slavePath = "userdata/slaves/";
    private static final int socketTimeout = 10000; // 10 seconds, for Socket
    // on a SocketTimeout
    private static AbstractBasicIssuer _basicIssuer = null;

    private SslConfiguration _sslConfig;
    protected Map<String, RemoteSlave> _rSlaves = new ConcurrentHashMap<>();
    /** the slave listener on the first address of master.slave.ip (or on all interfaces) */
    protected SSLServerSocket _serverSocket;
    /** every slave listener, one per address of master.slave.ip, _serverSocket first */
    protected final List<SSLServerSocket> _serverSockets = new ArrayList<>();
    private final Object _acceptLock = new Object();
    protected MasterProtocolCentral _central;
    private int _port;
    private boolean _listForSlaves = true;
    private SlaveCertificateWarning _certificateWarning = new SlaveCertificateWarning(false);

    public SlaveManager() throws SlaveFileException {
        super(SETTING_PREFIX);
        try {
            _sslConfig = load(Paths.get(""));
            SSLService.getSSLService().registerSSLConfiguration(SETTING_PREFIX, _sslConfig);
        } catch (Exception e) {
            throw new FatalException(e);
        }

        _port = Integer.parseInt(PropertyHelper.getProperty(GlobalContext.getConfig().getMainProperties(), "master.bindport"));
        _central = new MasterProtocolCentral();
        loadSlaves();
        _certificateWarning = new SlaveCertificateWarning(SSLService.isCertificateVerificationDisabled(_sslConfig));
        _certificateWarning.logStartup(getSlaves());
        String hostnameNote = SSLService.serverHostnameNote(SETTING_PREFIX, _sslConfig);
        if (hostnameNote != null) {
            logger.info(hostnameNote);
        }
        String clientAuthNote = SSLService.serverClientAuthNote(SETTING_PREFIX, _sslConfig);
        if (clientAuthNote != null) {
            logger.warn(clientAuthNote);
        }
    }

    /**
     * Constructor to be used in unit tests
     *
     * @param reason For debugging purposes to tell someone reading logs why we used this constructor
     */
    protected SlaveManager(String reason) {
        super(SETTING_PREFIX);
        logger.warn("Initialized a SlaveManager using a indirect route - {}", reason);
    }

    public static AbstractBasicIssuer getBasicIssuer() {
        // avoid unnecessary lookups.
        if (_basicIssuer == null) {
            _basicIssuer = (AbstractBasicIssuer) GlobalContext.getGlobalContext().getSlaveManager().getProtocolCentral().getIssuerForClass(AbstractBasicIssuer.class);
        }
        return _basicIssuer;
    }

    private void loadSlaves() throws SlaveFileException {
        File slavePathFile = new File(slavePath);
        if (!slavePathFile.exists() && !slavePathFile.mkdirs()) {
            throw new SlaveFileException(new IOException("Error creating directories: " + slavePathFile));
        }

        String[] names = slavePathFile.list();
        if (names == null) {
            throw new SlaveFileException("Unable to list directory: "+slavePathFile);
        }
        for (String slavePath : names) {

            // Ignore anything that does not end with these extensions
            if (!slavePath.endsWith(".xml") && !slavePath.endsWith(".json")) {
                continue;
            }

            String slaveName = slavePath.substring(0, slavePath.lastIndexOf('.'));

            try {
                getSlaveByNameUnchecked(slaveName);
            } catch (ObjectNotFoundException e) {
                throw new SlaveFileException(e);
            }
        }
    }

    /**
     * Slave names that may be used to build the path of a slave file: letters, digits, '.', '_' and '-', not
     * starting with '.', at most 128 characters. A name a slave sends before it is authenticated, or a name typed
     * in SITE ADDSLAVE, must match before it reaches the filesystem.
     */
    private static final Pattern VALID_SLAVE_NAME = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}");

    /**
     * @return true when {@code slaveName} can safely be used in the path of a slave file under userdata/slaves/
     */
    public static boolean isValidSlaveName(String slaveName) {
        return slaveName != null && VALID_SLAVE_NAME.matcher(slaveName).matches();
    }

    /**
     * @throws IllegalArgumentException when the name is not a valid slave name, see {@link #isValidSlaveName}
     */
    public void newSlave(String slaveName) {
        if (!isValidSlaveName(slaveName)) {
            throw new IllegalArgumentException("Invalid slave name, use letters, digits, '.', '_' and '-'"
                    + " (not starting with '.'), at most 128 characters");
        }
        addSlave(new RemoteSlave(slaveName));
    }

    public synchronized void addSlave(RemoteSlave rSlave) {
        _rSlaves.put(rSlave.getName(), rSlave);
    }

    private RemoteSlave getSlaveByNameUnchecked(String slaveName) throws ObjectNotFoundException {
        if (slaveName == null) {
            throw new NullPointerException();
        }
        try (InputStream in = new FileInputStream(getSlaveFile(slaveName))) {
            logger.debug("Loading slave '{}' Json data from disk.", slaveName);
            RemoteSlave rSlave = JsonData.read(in, RemoteSlave.class);
            if (rSlave.getName().equals(slaveName)) {
                _rSlaves.put(slaveName, rSlave);
                return rSlave;
            }
            logger.warn("Tried to lookup a slave with the same name, different case", new Throwable());
            throw new ObjectNotFoundException();
        } catch (FileNotFoundException e) {
            // Lets see if there is a legacy xml slave file to load
            return getSlaveByXMLNameUnchecked(slaveName);
        } catch (Exception e) {
            throw new FatalException("Error loading " + slaveName + " : " + e.getMessage(), e);
        }
    }

    private RemoteSlave getSlaveByXMLNameUnchecked(String slaveName) throws ObjectNotFoundException {
        RemoteSlave rSlave;
        File xmlSlaveFile = getXMLSlaveFile(slaveName);
        try (XMLDecoder in = new XMLDecoder(new BufferedInputStream(new FileInputStream(xmlSlaveFile)))) {
            logger.debug("Loading slave '{}' XML data from disk.", slaveName);
            ClassLoader prevCL = Thread.currentThread().getContextClassLoader();
            rSlave = (RemoteSlave) in.readObject();
            Thread.currentThread().setContextClassLoader(prevCL);

            if (rSlave.getName().equals(slaveName)) {
                _rSlaves.put(slaveName, rSlave);
                // Commit new json slave file and delete old xml
                rSlave.commit();
                if (!xmlSlaveFile.delete()) {
                    logger.error("Failed to delete old xml slave file: {}", xmlSlaveFile.getName());
                }
                return rSlave;
            }
            logger.warn("Tried to lookup a slave with the same name, different case", new Throwable());
            throw new ObjectNotFoundException();
        } catch (FileNotFoundException e) {
            throw new ObjectNotFoundException(e);
        } catch (Exception e) {
            throw new FatalException("Error loading " + slaveName, e);
        }
    }

    protected File getSlaveFile(String slaveName) {
        return new File(slavePath + slaveName + ".json");
    }

    protected File getXMLSlaveFile(String slaveName) {
        return new File(slavePath + slaveName + ".xml");
    }

    public void addShutdownHook() {
        // add shutdown hook last
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            getGlobalContext().getSlaveManager().listForSlaves(false);
            logger.info("Running shutdown hook");
            for (RemoteSlave rSlave : _rSlaves.values()) {
                rSlave.shutdown();
            }
        }));
    }

    public void delSlave(String slaveName) {
        RemoteSlave rSlave;

        try {
            rSlave = getRemoteSlave(slaveName);
            File rSlaveFile = getSlaveFile(rSlave.getName());
            if (!rSlave.deleteFile(rSlaveFile)) {
                logger.error("Something did not go right while deleting {}", rSlaveFile);
            }
            rSlave.setOffline("Slave has been deleted");
            _rSlaves.remove(slaveName);
            getGlobalContext().getRoot().removeSlave(rSlave);
        } catch (ObjectNotFoundException e) {
            throw new IllegalArgumentException("Slave not found");
        } catch (FileNotFoundException e) {
            logger.debug("FileNotFoundException in delSlave()", e);
        }
    }

    public HashSet<RemoteSlave> findSlavesBySpace(int numOfSlaves, Set<RemoteSlave> exemptSlaves, boolean ascending) {
        Collection<RemoteSlave> slaveList = getSlaves();
        HashMap<Long, RemoteSlave> map = new HashMap<>();

        for (RemoteSlave rSlave : slaveList) {
            if (exemptSlaves.contains(rSlave)) {
                continue;
            }

            Long size;

            try {
                size = rSlave.getSlaveStatusAvailable().getDiskSpaceAvailable();
            } catch (SlaveUnavailableException e) {
                continue;
            }

            map.put(size, rSlave);
        }

        ArrayList<Long> sorted = new ArrayList<>(map.keySet());

        if (ascending) {
            Collections.sort(sorted);
        } else {
            sorted.sort(Collections.reverseOrder());
        }

        HashSet<RemoteSlave> returnMe = new HashSet<>();

        for (ListIterator<Long> iter = sorted.listIterator(); iter.hasNext(); ) {
            if (iter.nextIndex() == numOfSlaves) {
                break;
            }
            Long key = iter.next();
            RemoteSlave rSlave = map.get(key);
            returnMe.add(rSlave);
        }

        return returnMe;
    }

    public RemoteSlave findSmallestFreeSlave() {
        Collection<RemoteSlave> slaveList = getSlaves();
        long smallSize = Integer.MAX_VALUE;
        RemoteSlave smallSlave = null;

        for (RemoteSlave rSlave : slaveList) {
            long size;

            try {
                size = rSlave.getSlaveStatusAvailable().getDiskSpaceAvailable();
            } catch (SlaveUnavailableException e) {
                continue;
            }

            if (size < smallSize) {
                smallSize = size;
                smallSlave = rSlave;
            }
        }

        return smallSlave;
    }

    /**
     * Not cached at all since RemoteSlave objects cache their SlaveStatus
     */
    public SlaveStatus getAllStatus() {
        SlaveStatus allStatus = new SlaveStatus();

        for (RemoteSlave rSlave : getSlaves()) {
            try {
                allStatus = allStatus.append(rSlave.getSlaveStatusAvailable());
            } catch (SlaveUnavailableException e) {
                // slave is offline, continue
            }
        }

        return allStatus;
    }

    public HashMap<String, SlaveStatus> getAllStatusArray() {
        HashMap<String, SlaveStatus> ret = new HashMap<>(
                getSlaves().size());

        for (RemoteSlave rSlave : getSlaves()) {
            try {
                ret.put(rSlave.getName(), rSlave.getSlaveStatus());
            } catch (SlaveUnavailableException e) {
                ret.put(rSlave.getName(), null);
            }
        }

        return ret;
    }

    /**
     * Returns a modifiable list of available RemoteSlave's
     */
    public Collection<RemoteSlave> getAvailableSlaves() throws NoAvailableSlaveException {
        ArrayList<RemoteSlave> availableSlaves = new ArrayList<>();

        for (RemoteSlave rSlave : getSlaves()) {
            if (!rSlave.isAvailable()) {
                continue;
            }

            availableSlaves.add(rSlave);
        }

        if (availableSlaves.isEmpty()) {
            throw new NoAvailableSlaveException("No slaves online");
        }

        return availableSlaves;
    }

    public GlobalContext getGlobalContext() {
        return GlobalContext.getGlobalContext();
    }

    public RemoteSlave getRemoteSlave(String s) throws ObjectNotFoundException {
        RemoteSlave rSlave = _rSlaves.get(s);
        if (rSlave == null) {
            // only a valid name may be used to build the path of a slave file
            if (!isValidSlaveName(s)) {
                throw new ObjectNotFoundException("Invalid slave name");
            }
            return getSlaveByNameUnchecked(s);
        }
        return rSlave;
    }

    /**
     * The slave of that name among the slaves already loaded (at startup, or added since), without reading
     * anything from disk: used for the name a slave sends before it is authenticated.
     *
     * @throws ObjectNotFoundException when no loaded slave has that name
     */
    RemoteSlave getLoadedSlave(String slaveName) throws ObjectNotFoundException {
        RemoteSlave rSlave = slaveName == null ? null : _rSlaves.get(slaveName);
        if (rSlave == null) {
            throw new ObjectNotFoundException("No slave named that is loaded");
        }
        return rSlave;
    }

    public List<RemoteSlave> getSlaves() {
        if (_rSlaves == null) {
            throw new NullPointerException();
        }
        List<RemoteSlave> slaveList = new ArrayList<>(_rSlaves.values());
        Collections.sort(slaveList);
        return slaveList;
    }

    /**
     * Function to check if we have at least one slave online
     *
     * @return true if one or more slaves are online, false otherwise.
     */
    public boolean hasAvailableSlaves() {
        for (RemoteSlave remoteSlave : _rSlaves.values()) {
            if (remoteSlave.isAvailable()) {
                return true;
            }
        }
        return false;
    }

    public void listForSlaves(boolean portOpen) {
        _listForSlaves = portOpen;
    }

    /**
     * Binds the slave listener (master.bindport on master.slave.ip, see {@link Master#getSlaveBindIP()}).
     * Called by GlobalContext.init() at startup, before the accept thread ({@link #run()}) starts and before the
     * FTP listener: when the address can't be bound (not up on this host yet, a VPN interface for example, or the
     * port is in use) the exception stops the master, instead of only ending the accept thread while FTP keeps
     * running without a slave listener.
     *
     * @throws FatalException when the TLS setup fails or the address and port can't be bound
     */
    public void bindSlaveListener() {
        SSLServerSocketFactory factory;
        try {
            factory = SSLService.getSSLService().sslServerSocketFactory(_sslConfig);
        } catch (SSLServiceException e) {
            throw new FatalException("Cannot create the slave listener (master.bindport): TLS setup failed", e);
        }
        bindSlaveListener(factory);
    }

    /** {@link #bindSlaveListener()} with the given factory, for tests */
    void bindSlaveListener(SSLServerSocketFactory factory) {
        BindAddressList addresses = Master.getSlaveBindIPs();
        List<InetAddress> toBind = new ArrayList<>(addresses.getAddresses());
        if (toBind.isEmpty()) {
            toBind.add(null); // all interfaces, as before lists existed
        }
        List<SSLServerSocket> bound = new ArrayList<>();
        for (InetAddress address : toBind) {
            try {
                bound.add((SSLServerSocket) factory.createServerSocket(_port, 0, address));
            } catch (IOException e) {
                for (SSLServerSocket ss : bound) {
                    try {
                        ss.close();
                    } catch (IOException ignored) {
                    }
                }
                throw new FatalException(bindFailureMessage(address, _port, e), e);
            }
        }
        _serverSockets.clear();
        _serverSockets.addAll(bound);
        _serverSocket = bound.get(0);
        for (SSLServerSocket ss : bound) {
            logger.info("Listening for slaves on {}:{}", ss.getInetAddress().getHostAddress(), ss.getLocalPort());
        }
    }

    static String bindFailureMessage(InetAddress address, int port, IOException e) {
        String where = address == null ? "all interfaces" : address.getHostAddress();
        return "Cannot listen for slaves on " + where + " port " + port + " (master.slave.ip, or master.ip when"
                + " master.slave.ip is unset, and master.bindport in master.conf): " + e.getMessage()
                + ". Is this address up on this host (a VPN interface may come up after the master)? Refusing to"
                + " start without a slave listener";
    }

    public void run() {
        if (_serverSocket == null) {
            // normally bound by GlobalContext.init(), before this thread starts
            bindSlaveListener();
        }
        // one accept thread per extra address of master.slave.ip (RFC 0008 phase 2); this thread serves the first
        for (SSLServerSocket other : _serverSockets) {
            if (other == _serverSocket) {
                continue;
            }
            Thread t = new Thread(() -> acceptLoop(other), "Listening for slave connections on "
                    + InetAddressUtils.toShortString(other.getInetAddress()) + ":" + other.getLocalPort());
            t.setDaemon(true);
            t.start();
        }
        acceptLoop(_serverSocket);
    }

    private void acceptLoop(SSLServerSocket serverSocket) {
        while (_listForSlaves) {
            SSLSocket socket;
            try {
                socket = (SSLSocket) serverSocket.accept();
            } catch (Exception e) {
                logger.error("", e);
                continue;
            }
            // connections are handled one at a time, whichever listener accepted them, as with a single listener
            synchronized (_acceptLock) {
                try {
                    handleSlaveConnection(socket);
                } catch (Throwable t) {
                    // an Error on one connection must not end the thread of this listener
                    logger.error("Could not handle the connection from {}, closing it",
                            socket.getRemoteSocketAddress(), t);
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    private void handleSlaveConnection(SSLSocket socket) {
        RemoteSlave rSlave;
        ObjectInputStream in;
        ObjectOutputStream out;
        SlaveHandshakeFilter filter;

        try {
            logger.debug("[{}] Accepted new connection", socket.getRemoteSocketAddress());
            socket.setSoTimeout(socketTimeout);
            // Small commands and replies go both ways on this connection, often from several threads at
            // once: don't let Nagle's algorithm hold a reply back until the previous message is acknowledged
            socket.setTcpNoDelay(true);
            logger.debug("[{}] Enabled ciphers for this new connection are as follows: '{}'",
                    socket.getRemoteSocketAddress(), Arrays.toString(socket.getEnabledCipherSuites()));
            logger.debug("[{}] Enabled protocols for this new connection are as follows: '{}'",
                    socket.getRemoteSocketAddress(), Arrays.toString(socket.getEnabledProtocols()));
            socket.setUseClientMode(false);
            socket.startHandshake();

            out = new ObjectOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            out.flush();
            filter = new SlaveHandshakeFilter();
            in = new ObjectInputStream(filter.limit(new BufferedInputStream(socket.getInputStream())));
            in.setObjectInputFilter(filter);

            String slaveName = RemoteSlave.getSlaveNameFromObjectInput(in);

            try {
                // the slave is not authenticated yet: never read a file from disk for the name it sent
                rSlave = getLoadedSlave(slaveName);
            } catch (ObjectNotFoundException e) {
                out.writeObject(new AsyncCommandArgument("", "error", "Connection refused"));
                out.flush();
                if (isValidSlaveName(slaveName)) {
                    logger.error("Slave {} does not exist, use \"site addslave\"", slaveName);
                } else {
                    logger.error("Refused connection from {}: invalid slave name", socket.getInetAddress());
                }
                socket.close();
                return;
            }

            if (rSlave.isOnline()) {
                out.writeObject(new AsyncCommandArgument("", "error", "Connection refused"));
                out.flush();
                socket.close();
                throw new IOException("Already online: " + slaveName);
            }
        } catch (Exception e) {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }

            logger.error("", e);

            return;
        }

        try {
            if (!rSlave.checkConnect(socket)) {
                out.writeObject(new AsyncCommandArgument("", "error", "Connection refused"));
                out.flush();
                logger.error("{} is not a valid ip for {}", socket.getInetAddress(), rSlave.getName());
                socket.close();

                return;
            }

            if (!rSlave.checkCertificate(socket)) {
                out.writeObject(new AsyncCommandArgument("", "error", "Connection refused"));
                out.flush();
                logger.error("Refused connection from {} for {}: TLS client certificate does not match the pinned fingerprint", socket.getInetAddress(), rSlave.getName());
                socket.close();

                return;
            }

            _certificateWarning.slaveConnected(rSlave.getName(), rSlave.getProperty(SlaveCertificatePin.PROPERTY),
                    SlaveCertificatePin.peerCertificate(socket));
            _certificateWarning.slaveKeyChecked(rSlave.getName(), SharedTlsKey.sameKey(socket));

            // Only now that the mask and the pinned certificate are checked may the slave send other objects
            filter.authenticated();
            PasvAddrWarning.logIfNeeded(rSlave.getName(), rSlave.getProperty(PasvAddrWarning.PASV_ADDR, null),
                    socket.getInetAddress());
            rSlave.connect(socket, in, out);
        } catch (Exception e) {
            rSlave.setOffline(e);
            logger.error(e);
        } catch (Throwable t) {
            logger.fatal("Throwable in SlaveManager loop", t);
        }
    }

    /**
     * Cancels all transfers in directory
     */
    public void cancelTransfersInDirectory(DirectoryHandle dir) {
        for (RemoteSlave rs : getSlaves()) {
            try {
                for (RemoteTransfer rt : rs.getTransfers()) {
                    String path = rt.getPathNull();
                    if (path != null) {
                        if (path.startsWith(dir.getPath())) {
                            rt.abort("Directory is nuked");
                        }
                    }
                }
            } catch (SlaveUnavailableException ignore) {
            }
        }
    }

    /**
     * Accepts directories and does the physical deletes asynchronously Waits
     * for a response and handles errors on each slave Use
     * RemoteSlave.simpleDelete(path) if you want to delete files
     *
     * @param directory The directory path to delete
     */
    public void deleteOnAllSlaves(DirectoryHandle directory) {
        HashMap<RemoteSlave, String> slaveMap = new HashMap<>();
        Collection<RemoteSlave> slaves = new ArrayList<>(_rSlaves.values());
        for (RemoteSlave rSlave : slaves) {
            String index;
            try {
                AbstractBasicIssuer basicIssuer = (AbstractBasicIssuer) getIssuerForClass(AbstractBasicIssuer.class);
                index = basicIssuer.issueDeleteToSlave(rSlave, directory.getPath());
                slaveMap.put(rSlave, index);
            } catch (SlaveUnavailableException e) {
                rSlave.addQueueDelete(directory.getPath());
            }
        }
        for (Entry<RemoteSlave, String> slaveEntry : slaveMap.entrySet()) {
            RemoteSlave rSlave = slaveEntry.getKey();
            String index = slaveEntry.getValue();
            try {
                rSlave.fetchResponse(index, 300000);
            } catch (SlaveUnavailableException e) {
                rSlave.addQueueDelete(directory.getPath());
            } catch (RemoteIOException e) {
                if (e.getCause() instanceof FileNotFoundException) {
                    continue;
                }
                rSlave.setOffline("IOException deleting file, check logs for specific error");
                rSlave.addQueueDelete(directory.getPath());
                logger.error("IOException deleting file, file will be deleted when slave comes online", e);
                rSlave.addQueueDelete(directory.getPath());
            }
        }
    }

    public void renameOnAllSlaves(String fromPath, String toDirPath, String toName) {
        synchronized (this) {
            for (RemoteSlave rSlave : _rSlaves.values()) {
                rSlave.simpleRename(fromPath, toDirPath, toName);
            }
        }
    }

    public MasterProtocolCentral getProtocolCentral() {
        return _central;
    }

    public AbstractIssuer getIssuerForClass(Class<?> clazz) {
        return _central.getIssuerForClass(clazz);
    }

    public void resetDay(Date d) {
        for (RemoteSlave rs : _rSlaves.values()) {
            rs.resetDay(d);
            rs.commit();
        }
    }

    public void resetHour(Date d) {
        for (RemoteSlave rs : _rSlaves.values()) {
            rs.resetHour(d);
            rs.commit();
        }
    }

    public void resetMonth(Date d) {
        for (RemoteSlave rs : _rSlaves.values()) {
            rs.resetMonth(d);
            rs.commit();
        }
    }

    public void resetWeek(Date d) {
        for (RemoteSlave rs : _rSlaves.values()) {
            rs.resetWeek(d);
            rs.commit();
        }
    }

    public void resetYear(Date d) {
        for (RemoteSlave rs : _rSlaves.values()) {
            rs.resetYear(d);
            rs.commit();
        }
    }

    protected String getSettingAsString(String key) throws Exception {
        logger.debug("Looking up key: {} as String", key);
        return GlobalContext.getConfig().getMainProperties().getProperty(key);
    }

    protected char[] getSecureSetting(String key) throws Exception {
        logger.debug("!!NOT IMPLEMENTED!! Looking up key: {} as char[] - !!NOT IMPLEMENTED!!", key);
        return null;
    }

    protected List<String> getSettingAsList(String key) throws Exception {
        logger.debug("Looking up key: {} as List<String>", key);
        return PropertyHelper.getStringListedProperty(GlobalContext.getConfig().getMainProperties(), key);
    }
}
