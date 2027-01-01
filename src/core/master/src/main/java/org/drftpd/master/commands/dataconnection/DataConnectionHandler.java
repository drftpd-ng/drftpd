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
package org.drftpd.master.commands.dataconnection;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.dynamicdata.Key;
import org.drftpd.common.exceptions.*;
import org.drftpd.common.io.PermissionDeniedException;
import org.drftpd.common.network.PassiveConnection;
import org.drftpd.common.slave.ConnectInfo;
import org.drftpd.common.slave.TransferStatus;
import org.drftpd.common.util.Bytes;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.config.ConfigInterface;
import org.drftpd.master.Master;
import org.drftpd.master.commands.CommandInterface;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.StandardCommandManager;
import org.drftpd.master.commands.dataconnection.event.SlowTransferEvent;
import org.drftpd.master.commands.login.ClientCertificate;
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.Checksum;
import org.drftpd.common.network.InetAddressUtils;
import org.drftpd.common.util.BindAddressList;
import org.drftpd.master.network.FtpReply;
import org.drftpd.master.network.Session;
import org.drftpd.master.network.TransferState;
import org.drftpd.master.slavemanagement.PassiveAddresses;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.slavemanagement.SlaveManager;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.util.FtpRequest;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.ListUtils;
import org.drftpd.master.vfs.ObjectNotValidException;
import org.drftpd.slave.exceptions.FileExistsException;
import org.drftpd.slave.network.Transfer;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.security.cert.CertificateEncodingException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Function;


/**
 * @author mog
 * @author zubov
 * @version $Id$
 */
public class DataConnectionHandler extends CommandInterface {
    public static final Key<Long> CHECKSUM = new Key<>(DataConnectionHandler.class, "checksum");
    public static final Key<FileHandle> TRANSFER_FILE = new Key<>(DataConnectionHandler.class, "transfer_file");
    public static final Key<RemoteSlave> TRANSFER_SLAVE = new Key<>(DataConnectionHandler.class, "transfer_slave");
    public static final Key<InetAddress> TRANSFER_SLAVE_INET_ADDRESS = new Key<>(DataConnectionHandler.class, "transfer_slave_inetAddress");
    public static final Key<Character> TRANSFER_TYPE = new Key<>(DataConnectionHandler.class, "transfer_type");
    public static final Key<String> INET_ADDRESS = new Key<>(DataConnectionHandler.class, "inetAddress");
    public static final Key<TransferStatus> XFER_STATUS = new Key<>(DataConnectionHandler.class, "transferStatus");
    public static final Key<Long> MIN_XFER_SPEED = new Key<>(DataConnectionHandler.class, "minTransferSpeed");

    /** Milliseconds at the start of a transfer during which the slave does not check MIN_XFER_SPEED */
    public static final Key<Long> XFER_GRACE = new Key<>(DataConnectionHandler.class, "transferGrace");
    public static final Key<Long> MAX_XFER_SPEED = new Key<>(DataConnectionHandler.class, "maxTransferSpeed");
    /** Set once the client sent "EPSV ALL": from then on only EPSV may be used (RFC 2428). */
    public static final Key<Boolean> EPSV_ALL = new Key<>(DataConnectionHandler.class, "epsvAll");
    /**
     * Set by "OPTS EPSV ADDRESS ON": EPSV may then name the slave that serves a file transfer
     * (docs/rfc/0007-epsv-address-extension.md). Off by default, so other clients see RFC 2428 replies.
     */
    public static final Key<Boolean> EPSV_ADDRESS = new Key<>(DataConnectionHandler.class, "epsvAddress");
    /**
     * Set by "CEPR ON", the command glFTPd uses for the same purpose: every 229 reply to EPSV then names an
     * address, for file transfers as with EPSV_ADDRESS, and for listings as well. Off by default.
     */
    public static final Key<Boolean> CEPR = new Key<>(DataConnectionHandler.class, "cepr");
    private static final Logger logger = LogManager.getLogger(DataConnectionHandler.class);
    private ResourceBundle _bundle;

    public void initialize(String method, String pluginName, StandardCommandManager cManager) {
        super.initialize(method, pluginName, cManager);
        _bundle = cManager.getResourceBundle();

        _featReplies = populateFeat(method);
    }

    public CommandResponse doAUTH(CommandRequest request) {
        SSLContext ctx = GlobalContext.getGlobalContext().getSSLContext();
        if (ctx == null) {
            return new CommandResponse(400, "SSL not configured");
        }

        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
        Socket s = conn.getControlSocket();

        //reply success
        conn.printOutput(new FtpReply(234, request.getCommand() + " " + request.getArgument() + " successful").toString());
        SSLSocket sslSock = null;
        try {
            sslSock = (SSLSocket) ctx.getSocketFactory().createSocket(s, s.getInetAddress().getHostAddress(), s.getPort(), true);
            conn.setControlSocket(sslSock);
            sslSock.setUseClientMode(false);
            sslSock.setSoTimeout(10000);
            String[] cipherSuites = GlobalContext.getConfig().getCipherSuites();
            if (cipherSuites != null) {
                sslSock.setEnabledCipherSuites(cipherSuites);
            }
            String[] sslProtocols = GlobalContext.getConfig().getSSLProtocols();
            if (sslProtocols != null) {
                sslSock.setEnabledProtocols(sslProtocols);
            }
            GlobalContext.getGlobalContext().getClientAuthMode().apply(sslSock);
            logger.debug("[{}] Enabled ciphers for this new connection are as follows: '{}'",
                    sslSock.getRemoteSocketAddress(), Arrays.toString(sslSock.getEnabledCipherSuites()));
            logger.debug("[{}] Enabled protocols for this new connection are as follows: '{}'",
                    sslSock.getRemoteSocketAddress(), Arrays.toString(sslSock.getEnabledProtocols()));
            sslSock.startHandshake();
            String fingerprint = ClientCertificate.presentedFingerprint(sslSock);
            if (fingerprint == null) {
                conn.remove(BaseFtpConnection.CLIENTCERT);
            } else {
                conn.setObject(BaseFtpConnection.CLIENTCERT, fingerprint);
                logger.debug("[{}] Client certificate {}", sslSock.getRemoteSocketAddress(), fingerprint);
            }
            conn.securityExchangeCompleted();
        } catch (IOException | CertificateEncodingException e) {
            logger.warn("", e);
            if (sslSock != null) {
                try {
                    sslSock.close();
                } catch (IOException e2) {
                    logger.debug("error closing SSLSocket connection");
                }
            }
            conn.stop(e.getMessage());
        }

        return null;
    }

    /**
     * <code>MODE &lt;SP&gt; <mode-code> &lt;CRLF&gt;</code><br>
     * <p>
     * The argument is a single Telnet character code specifying the data
     * transfer modes described in the Section on Transmission Modes.
     */
    public CommandResponse doMODE(CommandRequest request) {

        // argument check
        if (!request.hasArgument()) {
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        if (request.getArgument().equalsIgnoreCase("S")) {
            return StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        }

        return StandardCommandManager.genericResponse("RESPONSE_504_COMMAND_NOT_IMPLEMENTED_FOR_PARM");
    }

    /**
     * {@code PASV <CRLF>}<br>
     * <p>
     * This command requests the server-DTP to "listen" on a data port (which is
     * not its default data port) and to wait for a connection rather than
     * initiate one upon receipt of a transfer command. The response to this
     * command includes the host and port address this server is listening on.
     */
    public CommandResponse doPASVandCPSV(CommandRequest request) {

        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
        if (isEpsvAll(conn)) {
            return epsvAllResponse(request.getCommand());
        }
        TransferState ts = conn.getTransferState();
        ts.setPasv(true);
        if (!ts.isPreTransfer()) {
            reset(conn);
            return new CommandResponse(500, "You need to use a client supporting PRET (PRE Transfer) to use PASV");
        }

        if (request.getCommand().equalsIgnoreCase("CPSV")) {
            conn.getTransferState().setSSLHandshakeClientMode(true);
        }

        InetSocketAddress address = null;

        if (ts.isLocalPreTransfer()) {
            logger.debug("PASV initiate local transfer");
            // setup a PassiveConnection for a local transfer, LIST/NLST
            PassiveConnection pc;
            InetAddress bindIP;
            String pasvAddr = masterPasvAddr();
            InetSocketAddress announced = pasvAddr == null ? null : new InetSocketAddress(pasvAddr, 0);
            try {
                bindIP = masterPasvBindIP(Master.getDataBindIPs(), conn.getControlSocket().getLocalAddress(),
                        announced == null ? null : announced.getAddress());
                pc = new PassiveConnection(ts.getSendFilesEncrypted() ? conn.getGlobalContext().getSSLContext() : null, conn.getGlobalContext().getPortRange(), false, bindIP);
            } catch (IOException e1) {
                reset(conn);
                return new CommandResponse(500, e1.getMessage());
            }
            if (announced == null) {
                address = new InetSocketAddress(masterPassiveAddress(bindIP, conn.getControlSocket().getLocalAddress()),
                        pc.getLocalPort());
            } else if (announced.isUnresolved()) {
                address = InetSocketAddress.createUnresolved(pasvAddr, pc.getLocalPort());
            } else {
                address = new InetSocketAddress(announced.getAddress(), pc.getLocalPort());
            }
            ts.setLocalPassiveConnection(pc);
        } else {
            // a 227 reply can only hold IPv4: use the slave's IPv4 address when it has one
            SlaveListen listen = listenOnSlave(conn, ts, "PASV",
                    addresses -> addresses.preferring(InetAddressUtils.AF_INET), null);
            if (listen.error() != null) {
                reset(conn);
                return listen.error();
            }
            address = listen.address();
        }

        logger.debug("PASV getting remote slave");
        RemoteSlave transferSlave = ts.getTransferSlave();
        logger.debug("PASV/CPSV finding {}", ts.isLocalPreTransfer() ? "master" : transferSlave.getName());
        if (conn.getRequest().getCommand().equals("CPSV")) {
            // can only reset it if the transfer was setup with CPSV
            ts.setSSLHandshakeClientMode(false);
        }

        if (address.getAddress() == null || address.getAddress().getHostAddress() == null) {
            return new CommandResponse(500,
                    "Address is unresolvable, check pasv_addr setting on " + transferSlave.getName());
        }

        if (!(address.getAddress() instanceof Inet4Address)) {
            // A 227 reply can only hold an IPv4 address (RFC 959)
            String where = ts.isLocalPreTransfer() ? "the master" : transferSlave.getName();
            logger.debug("PASV can't report IPv6 address {} of {}", address.getAddress(), where);
            reset(conn);
            CommandResponse response = new CommandResponse(500, "PASV can only report IPv4 addresses, but "
                    + where + " is at " + InetAddressUtils.toShortString(address.getAddress()));
            response.addComment("Use EPSV instead (for file transfers, if your client supports OPTS EPSV ADDRESS),"
                    + " or active mode (EPRT).");
            return response;
        }

        logger.debug("PASV getting addrStr to reply");
        String addrStr = address.getAddress().getHostAddress().replace('.', ',') +
                ',' + (address.getPort() >> 8) + ',' + (address.getPort() & 0xFF);
        CommandResponse response = new CommandResponse(227, "Entering Passive Mode (" + addrStr + ").");
        response.addComment("Using " + (ts.isLocalPreTransfer() ? "master" : transferSlave.getName()) + " for upcoming transfer");
        return response;
    }

    /** pasv_addr of perms.conf: where clients reach the master's own passive listeners, or null when it is unset.
     *  Package-private so tests can replace it. */
    String masterPasvAddr() {
        try {
            return GlobalContext.getConfig().getPasvAddress();
        } catch (NullPointerException e) {
            return null;
        }
    }

    /**
     * The address of the master's own listener for PASV: the one the reply names must be the one that listens. With
     * a pasv_addr that is in master.data.ip, that address; with another pasv_addr (behind a NAT), the first address
     * of its family; otherwise, as for EPSV, the address of the client's control connection when it is in the list,
     * else the first one of its family. Null for all interfaces (RFC 0008 phase 2).
     *
     * @param pasvAddr the resolved pasv_addr, null when it is unset or can't be resolved
     * @throws IOException when master.data.ip has no address of the family
     */
    static InetAddress masterPasvBindIP(BindAddressList addresses, InetAddress control, InetAddress pasvAddr)
            throws IOException {
        if (pasvAddr != null && addresses.hasFamilyOf(pasvAddr)) {
            return addresses.forControlAddress(pasvAddr);
        }
        return addresses.forControlAddress(control);
    }

    /**
     * Whether a client that got an EPSV reply (a port only) can reach a listener on {@code bindIP}: it connects to the
     * address it logged in on. With a pasv_addr that is not one of our addresses the master is behind a NAT, whose
     * rules we can't know, so EPSV is not refused then.
     */
    static boolean epsvCanReach(InetAddress bindIP, InetAddress control, boolean behindNat) {
        return behindNat || masterPassiveAddress(bindIP, control).equals(control);
    }

    /** Whether pasv_addr (null when unset) names an address that is not in master.data.ip, so one of a NAT. */
    static boolean isNatAddress(BindAddressList addresses, String pasvAddr) {
        return pasvAddr != null
                && !addresses.getAddresses().contains(new InetSocketAddress(pasvAddr, 0).getAddress());
    }

    /**
     * The address clients reach the master's own passive listener at, when no pasv_addr is set in perms.conf: the
     * address it is bound to, or the control connection's address when it listens on all interfaces.
     */
    static InetAddress masterPassiveAddress(InetAddress bindIP, InetAddress control) {
        return bindIP == null || bindIP.isAnyLocalAddress() ? control : bindIP;
    }

    /** The outcome of {@link #listenOnSlave}: the address the client connects to, or an error reply. */
    private record SlaveListen(InetSocketAddress address, CommandResponse error) {
    }

    /**
     * For PASV and EPSV after PRET RETR/STOR: picks a slave for the announced transfer, has it listen
     * for the client's data connection, and records the transfer and slave in the transfer state. A
     * slave that goes offline or can't listen is skipped. Doesn't reset the transfer state on errors:
     * PASV resets it, EPSV keeps the PRET.
     * <p>
     * The direction comes from the PRET command itself, not from {@link TransferState#isPASVDownload()},
     * which also needs the passive flag: EPSV only sets it once the reply is known to be good.
     * <p>
     * A slave still listening for an earlier PASV or EPSV of the same PRET is aborted first, so
     * repeating the command doesn't leave ports open on the slaves.
     *
     * @param chooser      picks which of the slave's passive addresses (pasv_addr, pasv_addr6) to announce;
     *                     null when the slave has none that resolves
     * @param beforeListen if not null, called with the selected slave and the chosen address (port 0)
     *                     before the slave is asked to listen; a non-null result is returned as the error
     * @return the passive address picked by the chooser (from the slave's pasv_addr or pasv_addr6) and
     *         the port, or the error to reply with
     */
    private SlaveListen listenOnSlave(BaseFtpConnection conn, TransferState ts, String command,
                                      Function<PassiveAddresses, InetAddress> chooser,
                                      BiFunction<RemoteSlave, InetSocketAddress, CommandResponse> beforeListen) {
        dropSlaveListen(ts);
        // EPSV replies follow the error table of the EPSV ADDRESS draft (section 4.8); PASV keeps its old codes
        boolean epsv = "EPSV".equals(command);
        char direction;
        String what;
        String pretCommand = ts.getPretRequest().getCommand();
        if ("RETR".equalsIgnoreCase(pretCommand)) {
            direction = Transfer.TRANSFER_SENDING_DOWNLOAD;
            what = "Download";
        } else if ("STOR".equalsIgnoreCase(pretCommand)) {
            direction = Transfer.TRANSFER_RECEIVING_UPLOAD;
            what = "Upload";
        } else if (epsv) {
            // the PRET was for another command and was refused (504), so there is no transfer to set up
            return new SlaveListen(null, new CommandResponse(503, "EPSV needs PRET RETR or PRET STOR first"));
        } else {
            return new SlaveListen(null, StandardCommandManager.genericResponse("RESPONSE_502_COMMAND_NOT_IMPLEMENTED"));
        }
        logger.debug("{} {} started", command, what);
        // slaves that could not listen for this transfer, they are not asked again for it
        List<RemoteSlave> cannotListen = new ArrayList<>();
        while (true) {
            RemoteSlave slave = null;
            // connection generation of the selected slave, read before the listen is issued
            long generation = 0L;
            try {
                slave = conn.getGlobalContext().getSlaveSelectionManager().getASlave(conn, direction,
                        ts.getTransferFile(), cannotListen);
                logger.debug("{} {} slave selected {}", command, what, slave.getName());
                generation = slave.getConnectionGeneration();
                // read before the listen, so a slave that is gone or announces the wrong address
                // isn't left listening
                PassiveAddresses addresses = slave.getPassiveAddresses();
                InetAddress chosen = chooser.apply(addresses);
                String pasvIp = chosen != null ? chosen.getHostAddress() : addresses.name();
                InetSocketAddress announced = chosen != null
                        ? new InetSocketAddress(chosen, 0)
                        : InetSocketAddress.createUnresolved(addresses.name(), 0);
                if (beforeListen != null) {
                    CommandResponse refusal = beforeListen.apply(slave, announced);
                    if (refusal != null) {
                        return new SlaveListen(null, refusal);
                    }
                }
                String index = SlaveManager.getBasicIssuer().issueListenToSlave(slave,
                        ts.getSendFilesEncrypted(), ts.getSSLHandshakeClientMode(), chosen);
                ConnectInfo ci = slave.fetchTransferResponseFromIndex(index, generation);
                logger.debug("{} {} fetch connection info {}", command, what, ci);
                ts.setTransfer(slave.getTransfer(ci.getTransferIndex()));
                int port = ts.getAddress().getPort();
                InetSocketAddress address = announced.isUnresolved()
                        ? InetSocketAddress.createUnresolved(pasvIp, port)
                        : new InetSocketAddress(announced.getAddress(), port);
                logger.debug("{} {} address selected {}", command, what, address.getHostString());
                ts.setTransferSlave(slave);
                return new SlaveListen(address, null);
            } catch (NoAvailableSlaveException e) {
                logger.error("{} {} NoAvailableSlaveException", command, what, e);
                return new SlaveListen(null, epsv
                        ? new CommandResponse(425, "Can't open data connection: no slave is available for this transfer")
                        : StandardCommandManager.genericResponse("RESPONSE_450_SLAVE_UNAVAILABLE"));
            } catch (SlaveUnavailableException e) {
                // try the next one
                logger.error("Slave unavailable for {}", what.toLowerCase(), e);
            } catch (RemoteIOException e) {
                // it answered, so it stays online with its running transfers: try another slave for this one
                logger.warn("Slave {} could not listen for a connection, trying another slave: {}", slave.getName(),
                        e.getCause().toString());
                cannotListen.add(slave);
            } catch (SSLUnavailableException e) {
                logger.error("{} {} SSLUnavailableException", command, what, e);
                // 421 would tell the client that the control connection is closing (RFC 959), which it isn't
                return new SlaveListen(null, new CommandResponse(epsv ? 425 : 421, e.getMessage()));
            }
        }
    }

    public CommandResponse doPBSZ(CommandRequest request) {

        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();

        if (!conn.hasSecurityExchangeCompleted()) {
            logger.warn("PBSZ Command received before Security Exchange has completed");
            return new CommandResponse(503, "Security exchange needs to be completed first");
        }

        String cmd = request.getArgument();

        if (cmd == null || cmd.length() == 0) {
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        if (!cmd.equals("0")) {
            logger.debug("Received a higher payload than 0, not supported, accepting it with a reply of 'PBSZ 0'");
            return new CommandResponse(200, "PBSZ=0");
        }

        return StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
    }

    /**
     * <code>PORT &lt;SP&gt; <host-port> &lt;CRLF&gt;</code><br>
     * <p>
     * The argument is a HOST-PORT specification for the data port to be used in
     * data connection. There are defaults for both the user and server data
     * ports, and under normal circumstances this command and its reply are not
     * needed. If this command is used, the argument is the concatenation of a
     * 32-bit internet host address and a 16-bit TCP port address. This address
     * information is broken into 8-bit fields and the value of each field is
     * transmitted as a decimal number (in character string representation). The
     * fields are separated by commas. A port command would be:
     * <p>
     * PORT h1,h2,h3,h4,p1,p2
     * <p>
     * where h1 is the high order 8 bits of the internet host address.
     */
    public CommandResponse doPORT(CommandRequest request) {

        // argument check
        if (!request.hasArgument()) {
            //Syntax error in parameters or arguments
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        StringTokenizer st = new StringTokenizer(request.getArgument(), ",");

        if (st.countTokens() != 6) {
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        // get data server
        String dataSrvName = st.nextToken() + '.' + st.nextToken() + '.' + st.nextToken() + '.' + st.nextToken();

        InetAddress clientAddr;
        try {
            clientAddr = InetAddress.getByName(dataSrvName);
        } catch (UnknownHostException ex) {
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
        if (isEpsvAll(conn)) {
            return epsvAllResponse(request.getCommand());
        }

        int clientPort;

        // get data server port
        try {
            int hi = Integer.parseInt(st.nextToken());
            int lo = Integer.parseInt(st.nextToken());
            clientPort = (hi << 8) | lo;
        } catch (NumberFormatException ex) {
            reset(conn);
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        return setActiveAddress(conn, new InetSocketAddress(clientAddr, clientPort));
    }

    /**
     * Checks and stores the address the client gave with PORT or EPRT, where a slave (or the master)
     * will connect to for the data connection.
     */
    private CommandResponse setActiveAddress(BaseFtpConnection conn, InetSocketAddress portAddress) {
        InetAddress clientAddr = portAddress.getAddress();
        InetAddress clientHostAddress = conn.getControlSocket().getInetAddress();

        if (InetAddressUtils.isPrivateAddress(clientAddr) && !InetAddressUtils.isPrivateAddress(clientHostAddress)) {
            CommandResponse response = new CommandResponse(501);
            response.addComment("==YOU'RE BEHIND A NAT ROUTER==");
            response.addComment("Configure the firewall settings of your FTP client");
            response.addComment("  to use your real IP: " + InetAddressUtils.toShortString(clientHostAddress));
            response.addComment("And set up port forwarding in your router.");
            response.addComment("Or you can just use a PRET capable client, see");
            response.addComment("  https://github.com/drftpd-ng/drftpd/wiki for PRET capable clients");

            reset(conn);
            return response;
        }

        conn.getTransferState().setPortAddress(portAddress);

        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");

        if (clientAddr.isLoopbackAddress()) {
            response.addComment("Ok, but distributed transfers won't work with local addresses");
        }

        // Notify the user that this is not his IP.
        // Good for NAT users that aren't aware that their IP has changed.
        if (!clientAddr.equals(clientHostAddress)) {
            response.addComment("FXP allowed. If you're not FXPing then set your IP to " +
                    InetAddressUtils.toShortString(clientHostAddress)
                    + " (usually in firewall settings)");
        }

        return response;
    }

    /**
     * <code>EPRT &lt;SP&gt; &lt;d&gt;&lt;net-prt&gt;&lt;d&gt;&lt;net-addr&gt;&lt;d&gt;&lt;tcp-port&gt;&lt;d&gt; &lt;CRLF&gt;</code><br>
     * <p>
     * RFC 2428 extended PORT, for IPv4 (protocol 1) and IPv6 (protocol 2), e.g.
     * {@code EPRT |2|2001:db8::1|5282|}. The slave doing the transfer connects to this address, so,
     * unlike EPSV, it works for transfers on slaves.
     */
    public CommandResponse doEPRT(CommandRequest request) {
        if (!request.hasArgument()) {
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }
        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
        if (isEpsvAll(conn)) {
            return epsvAllResponse(request.getCommand());
        }

        InetSocketAddress portAddress;
        try {
            portAddress = InetAddressUtils.parseEprt(request.getArgument().trim());
        } catch (InetAddressUtils.UnsupportedNetworkProtocolException e) {
            return new CommandResponse(522, "Network protocol not supported, use (1,2)");
        } catch (IllegalArgumentException e) {
            logger.debug("Invalid EPRT argument '{}': {}", request.getArgument(), e.getMessage());
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }
        return setActiveAddress(conn, portAddress);
    }

    /**
     * <code>EPSV [&lt;SP&gt; &lt;net-prt&gt; | &lt;SP&gt; ALL] &lt;CRLF&gt;</code><br>
     * <p>
     * RFC 2428 extended PASV. Its reply only contains a port: the client connects to the address
     * of the control connection, i.e. the master. So EPSV works for directory listings, which the
     * master sends itself, but on its own not for file transfers, which go directly to a slave.
     * Like PASV, EPSV needs a PRET first so we know which of the two it is.
     * <p>
     * Clients that sent "OPTS EPSV ADDRESS ON" (docs/rfc/0007-epsv-address-extension.md) also get
     * passive file transfers: the reply then names the slave, e.g. {@code (|2|2001:db8::20|6446|)},
     * taken from its pasv_addr or pasv_addr6 (see PassiveAddresses). Other clients are told to use
     * active mode instead, and a refused EPSV keeps the PRET, so the client can fall back without
     * sending it again.
     * <p>
     * Clients that sent "CEPR ON" get the same for file transfers, and listings name the master's address too.
     */
    public CommandResponse doEPSV(CommandRequest request) {
        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
        int controlFamily = InetAddressUtils.getAddressFamily(conn.getControlSocket().getLocalAddress());
        boolean cepr = conn.getObjectBoolean(CEPR);
        boolean withAddress = cepr || conn.getObjectBoolean(EPSV_ADDRESS);

        Integer protocol = null;
        if (request.hasArgument()) {
            String arg = request.getArgument().trim();
            if (arg.equalsIgnoreCase("ALL")) {
                conn.setObject(EPSV_ALL, true);
                return new CommandResponse(200, "EPSV ALL command successful");
            }
            try {
                protocol = Integer.parseInt(arg);
            } catch (NumberFormatException e) {
                return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
            }
            if (protocol != InetAddressUtils.AF_INET && protocol != InetAddressUtils.AF_INET6) {
                return new CommandResponse(522, "Network protocol not supported, use ("
                        + (withAddress ? "1,2" : String.valueOf(controlFamily)) + ")");
            }
            if (!withAddress && protocol != controlFamily) {
                // The data connection uses the control connection's address, so only its protocol works
                return new CommandResponse(522, "Network protocol not supported, use (" + controlFamily + ")");
            }
        }

        TransferState ts = conn.getTransferState();
        if (!ts.isPreTransfer()) {
            // Don't reset: the client may still send PRET and retry. 503 as in the EPSV ADDRESS draft (4.6, 4.8)
            return new CommandResponse(503, "You need to use a client supporting PRET (PRE Transfer) to use EPSV");
        }

        if (!ts.isLocalPreTransfer()) {
            if (withAddress) {
                return epsvOnSlave(conn, ts, protocol);
            }
            // The transfer will go to a slave, whose address a plain RFC 2428 reply can't contain.
            // Leave the PRET in place so the client can fall back to PASV, EPRT or PORT.
            CommandResponse response = new CommandResponse(500,
                    "EPSV can't be used for file transfers on this site, they go directly to a slave");
            response.addComment("Use active mode (EPRT or PORT), or PASV over IPv4.");
            response.addComment("Clients that support it can send OPTS EPSV ADDRESS ON (or CEPR ON) to get the slave's"
                    + " address.");
            return response;
        }

        if (protocol != null && protocol != controlFamily) {
            // listings come from the master, at the control connection's address
            return new CommandResponse(522, "Network protocol not supported, use (" + controlFamily + ")");
        }

        if (cepr) {
            return ceprOnMaster(conn, ts);
        }

        PassiveConnection pc;
        try {
            InetAddress control = conn.getControlSocket().getLocalAddress();
            BindAddressList addresses = Master.getDataBindIPs();
            InetAddress bindIP = addresses.forControlAddress(control);
            if (!epsvCanReach(bindIP, control, isNatAddress(addresses, masterPasvAddr()))) {
                // The client would connect to the control connection's address, where nothing listens. Leave the
                // PRET in place so it can fall back
                logger.debug("EPSV refused: master.data.ip gives {}, the control connection is on {}", bindIP, control);
                CommandResponse response = new CommandResponse(500, "EPSV can't be used for listings on this address");
                response.addComment("Use active mode (EPRT or PORT), or PASV over IPv4.");
                return response;
            }
            pc = new PassiveConnection(ts.getSendFilesEncrypted() ? conn.getGlobalContext().getSSLContext() : null,
                    conn.getGlobalContext().getPortRange(), false, bindIP);
        } catch (IOException e) {
            reset(conn);
            return new CommandResponse(500, e.getMessage());
        }
        ts.setPasv(true);
        ts.setLocalPassiveConnection(pc);
        logger.debug("EPSV listening on port {} for a local transfer", pc.getLocalPort());
        return new CommandResponse(229, InetAddressUtils.formatEpsvReply(pc.getLocalPort()));
    }

    /**
     * EPSV for a listing after "CEPR ON": the master listens as for PASV, and the reply names the address. That is
     * pasv_addr of perms.conf when it is of the control connection's protocol, else the address that listens.
     */
    private CommandResponse ceprOnMaster(BaseFtpConnection conn, TransferState ts) {
        InetAddress control = conn.getControlSocket().getLocalAddress();
        String pasvAddr = masterPasvAddr();
        InetAddress announced = pasvAddr == null ? null : new InetSocketAddress(pasvAddr, 0).getAddress();
        if (pasvAddr != null && announced == null) {
            // Leave the PRET in place, as for every refused EPSV, so the client can fall back
            return new CommandResponse(500, "Address is unresolvable, check pasv_addr setting on the master");
        }
        if (announced != null
                && InetAddressUtils.getAddressFamily(announced) != InetAddressUtils.getAddressFamily(control)) {
            announced = null;
        }
        if (announced == null && conn.getObject(BaseFtpConnection.BOUNCERALLOWED, false)) {
            // our end of the control connection faces the bouncer: of no use to the client, and not for it to see
            CommandResponse response = new CommandResponse(500, "EPSV can't name an address for listings through a"
                    + " bouncer, the master has no pasv_addr of this protocol");
            response.addComment("Use active mode (EPRT or PORT), or send CEPR OFF.");
            return response;
        }
        InetSocketAddress address;
        PassiveConnection pc;
        try {
            InetAddress bindIP = masterPasvBindIP(dataBindIPs(), control, announced);
            pc = listenOnMaster(conn, ts, bindIP);
            address = new InetSocketAddress(announced != null ? announced : masterPassiveAddress(bindIP, control),
                    pc.getLocalPort());
        } catch (IOException e) {
            reset(conn);
            return new CommandResponse(500, e.getMessage());
        }
        ts.setPasv(true);
        ts.setLocalPassiveConnection(pc);
        // the last data connection command wins: the listing must use this listener, not an earlier EPRT/PORT
        ts.setPortAddress(null);
        logger.debug("EPSV listening at {} for a local transfer", address);
        return new CommandResponse(229, InetAddressUtils.formatEpsvReply(address));
    }

    /** master.data.ip. Package-private so tests can replace it. */
    BindAddressList dataBindIPs() {
        return Master.getDataBindIPs();
    }

    /** The master's own listener for a listing. Package-private so tests can replace it. */
    PassiveConnection listenOnMaster(BaseFtpConnection conn, TransferState ts, InetAddress bindIP)
            throws IOException {
        return new PassiveConnection(ts.getSendFilesEncrypted() ? conn.getGlobalContext().getSSLContext() : null,
                conn.getGlobalContext().getPortRange(), false, bindIP);
    }

    /**
     * <code>CEPR [&lt;SP&gt; ON | OFF] &lt;CRLF&gt;</code><br>
     * <p>
     * Custom Extended Passive Reply, a command of glFTPd: with ON the client asks for the address in every 229
     * reply to EPSV, with OFF it gets RFC 2428 replies again. Without an argument the reply is the current state.
     * For the rest of the session, independent of OPTS EPSV ADDRESS. Accepted before and after login.
     */
    public CommandResponse doCEPR(CommandRequest request) {
        Session session = request.getSession();
        String arg = request.hasArgument() ? request.getArgument().trim() : "";
        if (arg.isEmpty()) {
            return new CommandResponse(200, "CEPR is " + (session.getObjectBoolean(CEPR) ? "ON" : "OFF"));
        }
        boolean on = arg.equalsIgnoreCase("ON");
        if (!on && !arg.equalsIgnoreCase("OFF")) {
            return new CommandResponse(501, "Syntax: CEPR [ON|OFF]");
        }
        session.setObject(CEPR, on);
        return new CommandResponse(200, on ? "CEPR enabled" : "CEPR disabled");
    }

    /**
     * EPSV after PRET RETR/STOR, for a client that enabled EPSV ADDRESS or CEPR: a slave listens like for
     * PASV, and the reply names it. Errors keep the PRET (RFC 0007), so the client can retry or
     * fall back to active mode.
     *
     * @param protocol the net-prt the client asked for with "EPSV 1" or "EPSV 2", or null for any
     */
    private CommandResponse epsvOnSlave(BaseFtpConnection conn, TransferState ts, Integer protocol) {
        // the net-prt and the slave's address are checked before the slave listens (draft 4.5 item 3).
        // The address is of the family the client asked for, else IPv6 with epsv_prefer_ipv6=1, else of
        // the control connection's; a slave without an address of the wanted family gets the other one,
        // which epsvSlaveReply refuses with 522 only when the client asked for a protocol
        int controlFamily = InetAddressUtils.getAddressFamily(conn.getControlSocket().getLocalAddress());
        int wanted = protocol != null ? protocol
                : epsvPreferIpv6() ? InetAddressUtils.AF_INET6 : controlFamily;
        SlaveListen listen = listenOnSlave(conn, ts, "EPSV", addresses -> addresses.preferring(wanted), (slave, announced) -> {
            CommandResponse check = epsvSlaveReply(announced, protocol, slave.getName());
            return check.getCode() == 229 ? null : check;
        });
        if (listen.error() != null) {
            undoEpsv(ts);
            return listen.error();
        }
        RemoteSlave slave = ts.getTransferSlave();
        CommandResponse response = epsvSlaveReply(listen.address(), protocol, slave.getName());
        if (response.getCode() != 229) {
            undoEpsv(ts);
            return response;
        }
        ts.setPasv(true);
        // the last data connection command wins: RETR/STOR must use this listen, not an earlier EPRT/PORT
        ts.setPortAddress(null);
        logger.debug("EPSV using {} at {} for the upcoming transfer", slave.getName(), listen.address());
        return response;
    }

    /**
     * master.conf key, 1 (or true) to turn on: a bare EPSV (with EPSV ADDRESS) gets the slave's IPv6
     * address when it has one, even when the control connection is IPv4. For a master reachable over
     * IPv4 only, with dual-stack slaves and clients that send a bare EPSV. A client without an IPv6
     * route then gets an address it can't reach, so it is off by default.
     */
    static final String EPSV_PREFER_IPV6 = "epsv_prefer_ipv6";

    private static final Set<String> WARNED_EPSV_PREFER_IPV6 = ConcurrentHashMap.newKeySet();

    /**
     * Whether epsv_prefer_ipv6 is on in master.conf. Read on each EPSV, so SITE RELOAD applies a change
     * without a restart.
     */
    boolean epsvPreferIpv6() {
        return epsvPreferIpv6(masterConf());
    }

    /**
     * master.conf as loaded now. SITE RELOAD replaces it with a new Properties object, so it must not be
     * kept between commands. Package-private so tests can replace it.
     */
    Properties masterConf() {
        ConfigInterface config = GlobalContext.getConfig();
        return config == null ? null : config.getMainProperties();
    }

    static boolean epsvPreferIpv6(Properties masterConf) {
        return masterConf != null && parseEpsvPreferIpv6(masterConf.getProperty(EPSV_PREFER_IPV6));
    }

    /**
     * Parses epsv_prefer_ipv6: 1 or true on, missing, 0 or false off. Anything else is off, with a
     * warning logged once per value, so a typo keeps the default behaviour.
     */
    static boolean parseEpsvPreferIpv6(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String v = value.trim();
        if (v.equals("1") || v.equalsIgnoreCase("true")) {
            return true;
        }
        if (!v.equals("0") && !v.equalsIgnoreCase("false") && WARNED_EPSV_PREFER_IPV6.add(v)) {
            logger.warn("Invalid {}={} in master.conf: expected 1 (on) or 0 (off), true or false; using 0",
                    EPSV_PREFER_IPV6, v);
        }
        return false;
    }

    /**
     * The reply to EPSV for a slave transfer, given where the slave listens. Package-private for tests.
     *
     * @param protocol  the net-prt the client asked for, or null for any
     * @param slaveName for the error messages
     * @return 229 with the extended tuple, 425 if the slave's pasv_addr doesn't resolve, or 522 if
     * it is of another protocol than the client asked for
     */
    static CommandResponse epsvSlaveReply(InetSocketAddress address, Integer protocol, String slaveName) {
        if (address.getAddress() == null) {
            return new CommandResponse(425,
                    "Can't open data connection: the address of " + slaveName + " is unresolvable, check its pasv_addr");
        }
        int family = InetAddressUtils.getAddressFamily(address.getAddress());
        if (protocol != null && protocol != family) {
            // the slave has no passive address of that protocol (pasv_addr / pasv_addr6)
            return new CommandResponse(522, "Network protocol not supported for this transfer, use (" + family + ")");
        }
        return new CommandResponse(229, InetAddressUtils.formatEpsvReply(address));
    }

    /**
     * Undoes what a refused EPSV set up: a slave listening for it, and the passive flag. Everything
     * else stays (the PRET and its file, REST, an EPRT/PORT address), so the client can fall back to
     * PASV, EPRT or PORT for the same transfer (draft 4.6).
     */
    private static void undoEpsv(TransferState ts) {
        dropSlaveListen(ts);
        ts.setPasv(false);
    }

    /** Aborts a slave transfer set up by an earlier PASV or EPSV and forgets it and its slave. */
    private static void dropSlaveListen(TransferState ts) {
        ts.resetTransfer();
        ts.setTransfer(null);
        ts.setTransferSlave(null);
    }

    private static boolean isEpsvAll(BaseFtpConnection conn) {
        return conn.getObjectBoolean(EPSV_ALL);
    }

    private static CommandResponse epsvAllResponse(String command) {
        return new CommandResponse(500, command + " not allowed after EPSV ALL");
    }

    public CommandResponse doPRET(CommandRequest request) {
        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
        reset(conn);
        TransferState ts = conn.getTransferState();
        ts.setPreTransferRequest(new FtpRequest(request.getArgument()));

        if (ts.isLocalPreTransfer()) {
            return new CommandResponse(200, "OK, planning to use master for upcoming LIST transfer");
        }
        return setTransferFileFromPRETRequest(request);
    }

    private CommandResponse setTransferFileFromPRETRequest(CommandRequest request) {
        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
        TransferState ts = conn.getTransferState();
        FtpRequest ghostRequest = ts.getPretRequest();
        if (ghostRequest == null) {
            throw new IllegalStateException("PRET was not called before setTransferFileFromPRETRequest()");
        }
        String cmd = ghostRequest.getCommand();
        if (!cmd.equals("RETR") && !cmd.equals("STOR")) {
            // Refused, but the PRET stays like after any refused PRET (RFC 0007): PASV and EPSV answer for it.
            // No transfer is planned, so no path is remembered and RETR/STOR are not checked against it.
            return StandardCommandManager.genericResponse("RESPONSE_504_COMMAND_NOT_IMPLEMENTED_FOR_PARM");
        }
        User user = request.getSession().getUserNull(request.getUser());
        if (user == null) {
            reset(conn);
            return new CommandResponse(550, "Unable to get correct User file");
        }

        if (ts.getPretRequest().getArgument() == null) {
            reset(conn);
            return new CommandResponse(550, "Unable to get PretRequest Argument");
        }
        // remembered so RETR/STOR can check they name this same path (see checkPretMatchesTransfer)
        ts.setPretPath(pretPath(conn.getCurrentDirectory(), ts.getPretRequest().getArgument()));

        switch (cmd) {
            case "RETR" -> {
                FileHandle file;
                try {
                    file = conn.getCurrentDirectory().getFile(ts.getPretRequest().getArgument(), user);
                } catch (FileNotFoundException e) {
                    reset(conn);
                    return StandardCommandManager.genericResponse("RESPONSE_550_REQUESTED_ACTION_NOT_TAKEN");
                } catch (ObjectNotValidException e) {
                    reset(conn);
                    return new CommandResponse(550, "Requested target is not a file");
                }
                ts.setTransferFile(file);
                return new CommandResponse(200, "OK, planning for upcoming download");
            }
            case "STOR" -> {
                FileHandle file = null;
                try {
                    file = conn.getCurrentDirectory().getFile(ts.getPretRequest().getArgument(), user);
                } catch (FileNotFoundException e) {
                    // this is good, do nothing
                } catch (ObjectNotValidException e) {
                    // this is not good, file exists
                    // until we can upload multiple instances of files
                    reset(conn);
                    return StandardCommandManager.genericResponse("RESPONSE_553_REQUESTED_ACTION_NOT_TAKEN_FILE_EXISTS");
                }
                if (file != null) {
                    // this is not good, file exists
                    // until we can upload multiple instances of files
                    reset(conn);
                    return StandardCommandManager.genericResponse("RESPONSE_553_REQUESTED_ACTION_NOT_TAKEN_FILE_EXISTS");
                }
                file = conn.getCurrentDirectory().getNonExistentFileHandle(ts.getPretRequest().getArgument());

                if (!ListUtils.isLegalFileName(file.getName())) {
                    reset(conn);
                    return StandardCommandManager.genericResponse("RESPONSE_553_REQUESTED_ACTION_NOT_TAKEN");
                }
                ts.setTransferFile(file);
                return new CommandResponse(200, "OK, planning for upcoming upload");
            }
            default -> {
                return StandardCommandManager.genericResponse("RESPONSE_504_COMMAND_NOT_IMPLEMENTED_FOR_PARM");
            }
        }
    }

    public CommandResponse doSSCN(CommandRequest request) {
        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
        if (conn.getGlobalContext().getSSLContext() == null) {
            return new CommandResponse(500, "TLS not configured");
        }

        if (!(conn.getControlSocket() instanceof SSLSocket)) {
            return new CommandResponse(500, "You are not on a secure channel");
        }

        if (!conn.getTransferState().getSendFilesEncrypted()) {
            return new CommandResponse(500, "SSCN only works for encrypted transfers");
        }

        if (conn.getRequest().hasArgument()) {
            if (conn.getRequest().getArgument().equalsIgnoreCase("ON")) {
                conn.getTransferState().setSSLHandshakeClientMode(true);
            }
            if (conn.getRequest().getArgument().equalsIgnoreCase("OFF")) {
                conn.getTransferState().setSSLHandshakeClientMode(false);
            }
        }
        return sscnReply(conn.getTransferState().getSSLHandshakeClientMode());
    }

    /**
     * The reply to SSCN. glftpd and the clients (cbftp, FlashFXP, Indy) use 200; cbftp treats any other code as a
     * failed SSCN, so a 220 here broke TLS FXP whenever SSCN is used instead of CPSV.
     */
    static CommandResponse sscnReply(boolean clientMode) {
        return new CommandResponse(200, "SSCN:" + (clientMode ? "CLIENT" : "SERVER") + " METHOD");
    }

    public CommandResponse doPROT(CommandRequest request) {
        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
        if (conn.getGlobalContext().getSSLContext() == null) {
            return new CommandResponse(500, "TLS not configured");
        }

        if (!(conn.getControlSocket() instanceof SSLSocket)) {
            return new CommandResponse(500, "You are not on a secure channel");
        }

        if (!request.hasArgument()) {
            //clear
            conn.getTransferState().setSendFilesEncrypted(false);

            return StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        }

        if (!request.hasArgument() || (request.getArgument().length() != 1)) {
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        switch (Character.toUpperCase(request.getArgument().charAt(0))) {
            case 'C' -> {

                //clear
                conn.getTransferState().setSendFilesEncrypted(false);
                return StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
            }
            case 'P' -> {

                //private
                conn.getTransferState().setSendFilesEncrypted(true);
                return StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
            }
            default -> {
                return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
            }
        }
    }

    /**
     * <code>REST &lt;SP&gt; <marker> &lt;CRLF&gt;</code><br>
     * <p>
     * The argument field represents the server marker at which file transfer is
     * to be restarted. This command does not cause file transfer but skips over
     * the file to the specified data checkpoint. This command shall be
     * immediately followed by the appropriate FTP service command which shall
     * cause file transfer to resume.
     */
    public CommandResponse doREST(CommandRequest request) {
        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();

        // argument check
        if (!request.hasArgument()) {
            reset(conn);
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        String skipNum = request.getArgument();
        long resumePosition;

        try {
            resumePosition = Long.parseLong(skipNum);
        } catch (NumberFormatException ex) {
            reset(conn);
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        if (resumePosition < 0) {
            reset(conn);
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }
        conn.getTransferState().setResumePosition(resumePosition);

        return StandardCommandManager.genericResponse("RESPONSE_350_PENDING_FURTHER_INFORMATION");
    }

    /**
     * {@code STRU <SP> <structure-code> <CRLF>}<br>
     * <p>
     * The argument is a single Telnet character code specifying file structure.
     */
    public CommandResponse doSTRU(CommandRequest request) {

        // argument check
        if (!request.hasArgument()) {
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        if (request.getArgument().equalsIgnoreCase("F")) {
            return StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        }

        return StandardCommandManager.genericResponse("RESPONSE_504_COMMAND_NOT_IMPLEMENTED_FOR_PARM");
    }

    /**
     * {@code SYST <CRLF>}<br>
     * <p>
     * This command is used to find out the type of operating system at the
     * server.
     */
    public CommandResponse doSYST(CommandRequest request) {
        /*
         * String systemName = System.getProperty("os.name"); if(systemName ==
         * null) { systemName = "UNKNOWN"; } else { systemName =
         * systemName.toUpperCase(); systemName = systemName.replace(' ', '-'); }
         * String args[] = {systemName};
         */
        return StandardCommandManager.genericResponse("RESPONSE_215_SYSTEM_TYPE");

        //String args[] = { "UNIX" };
        //out.write(ftpStatus.getResponse(215, request, user, args));
    }

    /**
     * {@code TYPE <SP> <type-code> <CRLF>}<br>
     * <p>
     * The argument specifies the representation type.
     */
    public CommandResponse doTYPE(CommandRequest request) {
        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();

        // get type from argument
        if (!request.hasArgument()) {
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        // set it
        if (conn.getTransferState().setType(request.getArgument().charAt(0))) {
            return StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        }

        return StandardCommandManager.genericResponse("RESPONSE_504_COMMAND_NOT_IMPLEMENTED_FOR_PARM");
    }

    private String[] populateFeat(String method) {
        boolean sslContext = GlobalContext.getGlobalContext().getSSLContext() != null;
        if ("doAUTH".equals(method)) {
            return sslContext ? new String[]{"AUTH TLS"} : null;
        }
        if ("doPASVandCPSV".equals(method)) {
            return sslContext ? new String[]{"CPSV"} : null;
        }
        if ("doPBSZ".equals(method)) {
            return sslContext ? new String[]{"PBSZ"} : null;
        }
        if ("doSSCN".equals(method)) {
            return sslContext ? new String[]{"SSCN"} : null;
        }
        if ("doPRET".equals(method)) {
            return new String[]{"PRET"};
        }
        if ("doEPRT".equals(method)) {
            return new String[]{"EPRT"};
        }
        if ("doEPSV".equals(method)) {
            // EPSV ADDRESS: docs/rfc/0007-epsv-address-extension.md, enabled with OPTS (see Misc)
            return new String[]{"EPSV", "EPSV ADDRESS"};
        }
        if ("doCEPR".equals(method)) {
            return new String[]{"CEPR"};
        }
        return null;
    }

    public String getHelp(String cmd) {
        ResourceBundle bundle = ResourceBundle.getBundle(DataConnectionHandler.class.getName());
        if ("".equals(cmd))
            return bundle.getString("help.general") + "\n";
        else if ("rescan".equals(cmd))
            return bundle.getString("help.rescan") + "\n";
        else
            return "";
    }

    protected synchronized void reset(BaseFtpConnection conn) {
        conn.getTransferState().reset();
    }

    /**
     * The VFS path an argument names from {@code cwd}, resolved lexically the way the RETR/STOR pre-hooks resolve
     * it ({@link DirectoryHandle#getNonExistentFileHandle(String)}), with repeated separators collapsed so that
     * {@code x} from {@code /} and {@code /x} compare equal.
     */
    static String pretPath(DirectoryHandle cwd, String argument) {
        return cwd.getNonExistentFileHandle(argument).getPath().replaceAll("/{2,}", "/");
    }

    /**
     * After a PRET, the slave transfer is set up for the file PRET named, while the pre-hooks of RETR/STOR
     * (download/upload permissions, credits, dupe checks...) only look at the RETR/STOR argument. Both must
     * therefore name the same command and the same path, or a user could PRET a file they may not download
     * (or upload to) and then RETR/STOR one they may.
     *
     * @return null when the transfer may go on, else the 503 to send
     */
    static CommandResponse checkPretMatchesTransfer(TransferState ts, String cmd, DirectoryHandle cwd,
                                                    String argument) {
        if (!ts.isPreTransfer()) {
            return null;
        }
        if (ts.getPretPath() == null && !ts.isLocalPreTransfer()) {
            // a PRET that was refused (504) planned nothing, so there is nothing for RETR/STOR to differ from
            return null;
        }
        if (!ts.getPretRequest().getCommand().equalsIgnoreCase(cmd)) {
            return new CommandResponse(503, cmd.toUpperCase() + " does not match the PRET command ("
                    + ts.getPretRequest().getCommand() + ")");
        }
        if (!pretPath(cwd, argument).equals(ts.getPretPath())) {
            return new CommandResponse(503, cmd.toUpperCase() + " argument does not match PRET");
        }
        return null;
    }

    /**
     * {@code RETR <SP> <pathname> <CRLF>}<br>
     * <p>
     * This command causes the server-DTP to transfer a copy of the file,
     * specified in the pathname, to the server- or user-DTP at the other end of
     * the data connection. The status and contents of the file at the server
     * site shall be unaffected.
     * <p>
     * RETR 125, 150 (110) 226, 250 425, 426, 451 450, 550 500, 501, 421, 530
     * <p>
     * {@code STOR <SP> <pathname> <CRLF>}<br>
     * <p>
     * This command causes the server-DTP to accept the data transferred via the
     * data connection and to store the data as a file at the server site. If
     * the file specified in the pathname exists at the server site, then its
     * contents shall be replaced by the data being transferred. A new file is
     * created at the server site if the file specified in the pathname does not
     * already exist.
     * <p>
     * STOR 125, 150 (110) 226, 250 425, 426, 451, 551, 552 532, 450, 452, 553
     * 500, 501, 421, 530
     * <p>
     * ''zipscript?? renames bad uploads to .bad, how do we handle this with
     * resumes?
     */
    private CommandResponse transfer(CommandRequest request) {
        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
        TransferState ts = conn.getTransferState();
        Map<String, Object> env = new HashMap<>();
        if (!ts.getSendFilesEncrypted() &&
                GlobalContext.getConfig().checkPermission("denydatauncrypted", conn.getUserNull())) {
            reset(conn);
            return new CommandResponse(530, "USE SECURE DATA CONNECTION");
        }

        User user = request.getSession().getUserNull(request.getUser());
        String cmd = request.getCommand();
        char direction = TransferState.getDirectionFromRequest(new FtpRequest(cmd));
        boolean isStor = cmd.equalsIgnoreCase("STOR");
        boolean isRetr = cmd.equalsIgnoreCase("RETR");

        try {
            if (isStor && !ts.isPort() && !ts.isPasv()) {
                // reset(); already done in finally block
                return StandardCommandManager.genericResponse("RESPONSE_503_BAD_SEQUENCE_OF_COMMANDS");
            }

            // PASV after a PRET for something else (e.g. LIST) leaves no transfer file to work with
            if (ts.isPasv() && ts.isPreTransfer()
                    && ((isStor && !ts.isPASVUpload()) || (isRetr && !ts.isPASVDownload()))) {
                // reset(); already done in finally block
                return StandardCommandManager.genericResponse("RESPONSE_503_BAD_SEQUENCE_OF_COMMANDS");
            }

            // argument check
            if (!request.hasArgument()) {
                // reset(); already done in finally block
                return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
            }

            // the transfer uses the file PRET set up, but the pre-hooks only checked this command's argument
            CommandResponse pretMismatch = checkPretMatchesTransfer(ts, cmd,
                    request.getCurrentDirectory(), request.getArgument());
            if (pretMismatch != null) {
                // reset(); already done in finally block
                return pretMismatch;
            }

            // Checks maxsim up/down
            // _simup OR _simdown = 0, exempt
            int comparison;
            int count = BaseFtpConnection.countTransfersForUser(conn.getUserNull(), direction);
            env.put("maxsim", count);

            if (direction == Transfer.TRANSFER_RECEIVING_UPLOAD) {
                comparison = conn.getUserNull().getMaxSimUp();
                env.put("direction", "upload");
            } else {
                comparison = conn.getUserNull().getMaxSimDown();
                env.put("direction", "download");
            }

            if (comparison != 0 && count >= comparison) {
                return new CommandResponse(550,
                        conn.jprintf(_bundle, "transfer.err.maxsim", env, request.getUser()));
            }

            // get filenames

            if (isRetr && ts.isPort()) {
                if (ts.getTransferFile() == null) {
                    try {
                        ts.setTransferFile(conn.getCurrentDirectory().getFile(
                                request.getArgument(), user));
                    } catch (FileNotFoundException e) {
                        return StandardCommandManager.genericResponse("RESPONSE_550_REQUESTED_ACTION_NOT_TAKEN");
                    } catch (ObjectNotValidException e) {
                        return new CommandResponse(550, "Argument is not a file");
                    }
                } // else { ts.getTransferFile() is set, this is a PRET action
            }


            if (isStor && !ts.isPasv() && !ts.isPreTransfer()) {
                //setup upload
                FileHandle fh;
                // cannot use this FileHandle for anything but name, parent, and path it doesn't exist in the VFS yet!
                try {
                    fh = conn.getCurrentDirectory().getFile(conn.getRequest().getArgument(), user);
                } catch (FileNotFoundException e) {
                    // this is good, do nothing
                    // should be null already, but just for my (current) sanity
                    fh = null;
                } catch (ObjectNotValidException e) {
                    // this is not good, file exists
                    // until we can upload multiple instances of files
                    return StandardCommandManager.genericResponse("RESPONSE_553_REQUESTED_ACTION_NOT_TAKEN_FILE_EXISTS");
                }
                if (fh != null) {
                    // this is not good, file exists
                    // until we can upload multiple instances of files
                    return StandardCommandManager.genericResponse("RESPONSE_553_REQUESTED_ACTION_NOT_TAKEN_FILE_EXISTS");
                }
                fh = conn.getCurrentDirectory().getNonExistentFileHandle(conn.getRequest().getArgument());

                if (!ListUtils.isLegalFileName(fh.getName())) {
                    reset(conn);
                    return StandardCommandManager.genericResponse("RESPONSE_553_REQUESTED_ACTION_NOT_TAKEN");
                }
                ts.setTransferFile(fh);
            }

            //setup _rslave
            //if (isCpsv)
            if (ts.isPASVDownload()) {
                //check pre transfer
                try {
                    if (!ts.getTransferFile().getSlaves().contains(ts.getTransferSlave())) {
                        // reset(); already done in finally block
                        return StandardCommandManager.genericResponse("RESPONSE_503_BAD_SEQUENCE_OF_COMMANDS");
                    }
                } catch (FileNotFoundException e) {
                    // reset(); already done in finally block
                    return StandardCommandManager.genericResponse("RESPONSE_550_REQUESTED_ACTION_NOT_TAKEN");
                }
                // reset(); already done in finally block
            } else if (ts.isPASVUpload()) {
                // do nothing at this point
            } else if (ts.isPort()) {
                try {
                    if (direction == Transfer.TRANSFER_SENDING_DOWNLOAD) {
                        ts.setTransferSlave(conn.getGlobalContext()
                                .getSlaveSelectionManager().getASlave(
                                        conn,
                                        Transfer.TRANSFER_SENDING_DOWNLOAD,
                                        ts.getTransferFile()));
                    } else if (direction == Transfer.TRANSFER_RECEIVING_UPLOAD) {
                        ts.setTransferSlave(conn.getGlobalContext()
                                .getSlaveSelectionManager().getASlave(
                                        conn,
                                        Transfer.TRANSFER_RECEIVING_UPLOAD,
                                        ts.getTransferFile()));
                    } else {
                        // reset(); already done in finally block
                        throw new RuntimeException();
                    }
                } catch (NoAvailableSlaveException ex) {
                    // TODO: Might not be good to 450 reply always
                    // from rfc: 450 Requested file action not taken. File
                    // unavailable (e.g., file busy).
                    // reset(); already done in finally block
                    return StandardCommandManager.genericResponse("RESPONSE_450_SLAVE_UNAVAILABLE");
                }
            }

            if (isStor) {
                //setup upload
                FileHandle fh = ts.getTransferFile();
                // cannot use this FileHandle for anything but name, parent, and path
                // it doesn't exist in the VFS yet!
                try {
                    ts.setTransferFile(fh.getParent().createFile(conn.getUserNull(), fh.getName(), ts.getTransferSlave()));
                    ts.setTransferFileCreated(true);
                } catch (FileExistsException e) {
                    // reset is handled in finally
                    return StandardCommandManager.genericResponse(
                            "RESPONSE_553_REQUESTED_ACTION_NOT_TAKEN_FILE_EXISTS");
                } catch (FileNotFoundException e) {
                    // reset is handled in finally
                    logger.debug("", e);
                    return StandardCommandManager.genericResponse("RESPONSE_550_REQUESTED_ACTION_NOT_TAKEN");
                } catch (PermissionDeniedException e) {
                    return StandardCommandManager.deniedResponse("RESPONSE_530_ACCESS_DENIED", e);
                }
            }

            // setup _transfer

            if (ts.isPort()) {
                // a slave may still listen for a PASV/EPSV sent before the PORT/EPRT: it won't be used
                ts.resetTransfer();
                String index;
                long generation = ts.getTransferSlave().getConnectionGeneration();
                try {
                    index = SlaveManager.getBasicIssuer().issueConnectToSlave(ts.getTransferSlave(),
                            InetAddressUtils.toShortString(ts.getPortAddress().getAddress()), ts.getPortAddress()
                            .getPort(), ts.getSendFilesEncrypted(), ts.getSSLHandshakeClientMode());
                    ConnectInfo ci = ts.getTransferSlave().fetchTransferResponseFromIndex(index, generation);
                    ts.setTransfer(ts.getTransferSlave().getTransfer(ci.getTransferIndex()));
                } catch (SlaveUnavailableException e) {
                    return StandardCommandManager.genericResponse("RESPONSE_450_SLAVE_UNAVAILABLE");
                } catch (RemoteIOException e) {
                    // couldn't talk to the slave, this is bad - TODO: Should we allow certain IO Exceptions?
                    // This is setting stuff up, so whatever action we want it is not possible by the slave
                    ts.getTransferSlave().setOffline(e, generation);
                    return StandardCommandManager.genericResponse("RESPONSE_450_SLAVE_UNAVAILABLE");
                } catch (SSLUnavailableException e) {
                    return new CommandResponse(421, e.getMessage());
                }
            } else if (ts.isPASVDownload() || ts.isPASVUpload()) {
                //_transfer is already set up by doPASV()
            } else {
                // reset(); already done in finally block
                return StandardCommandManager.genericResponse("RESPONSE_503_BAD_SEQUENCE_OF_COMMANDS");
            }

            conn.getControlWriter().write(new FtpReply(150, "File status okay; about to open data connection "
                    + (isRetr ? "from " : "to ") + ts.getTransferSlave().getName() + ".").toString());
            conn.getControlWriter().flush();

            TransferStatus status = null;
            CommandResponse response = null;
            boolean transferEnded = false;
            boolean slowDenied = false;

            //transfer
            try {
                String address = request.getSession().getObject(INET_ADDRESS, "*@*");

                if (isRetr) {
                    ts.sendFile(ts.getTransferFile().getPath(), ts.getType(),
                            ts.getResumePosition(), address,
                            request.getObjectLong(MIN_XFER_SPEED),
                            request.getObjectLong(MAX_XFER_SPEED),
                            request.getObjectLong(XFER_GRACE));

                    while (true) {
                        synchronized (ts) {
                            status = ts.getTransferStatus();
                        }
                        if (status.isFinished()) {
                            break;
                        }

                        try {
                            Thread.sleep(50);
                        } catch (InterruptedException ignored) {}
                    }
                } else if (isStor) {
                    ts.receiveFile(ts.getTransferFile().getPath(), ts.getType(),
                            ts.getResumePosition(), address,
                            request.getObjectLong(MIN_XFER_SPEED),
                            request.getObjectLong(MAX_XFER_SPEED),
                            request.getObjectLong(XFER_GRACE));

                    while (true) {
                        synchronized (ts) {
                            status = ts.getTransferStatus();
                        }
                        // TODO - Improve abort handling here?
                        try {
                            ts.getTransferFile().setSize(status.getTransfered());
                        } catch (FileNotFoundException e) {
                            // Will happen if aborted and delete on abort set
                            // Check this and rethrow if needed
                            if (!conn.isAborted() || !Boolean.parseBoolean(GlobalContext.getConfig()
                                    .getMainProperties().getProperty("delete.upload.on.abort", "false"))) {
                                throw e;
                            }
                        }
                        if (status.isFinished()) {
                            break;
                        }
                        try {
                            Thread.sleep(50);
                        } catch (InterruptedException ignored) { }
                    }
                } else {
                    throw new RuntimeException();
                }
                if (conn.isAborted()) {
                    if (isStor && !ts.getTransferFile().exists()) {
                        response = new CommandResponse(226, "Transfer aborted - deleting file");
                    } else {
                        response = new CommandResponse(226, "Transfer aborted");
                    }
                }
                transferEnded = true;
            } catch (IOException ex) {
                boolean fxpDenied = false;

                if (ex instanceof TransferFailedException) {
                    if (ex.getCause() instanceof TransferSlowException) {
                        TransferSlowException tse = (TransferSlowException) ex.getCause();
                        status = tse.getStatus();
                        slowDenied = true;
                        transferEnded = true;
                        response = new CommandResponse(426, "You are transferring too slow");
                    } else if (ex.getCause() instanceof TransferDeniedException) {
                        fxpDenied = true;
                        response = new CommandResponse(426, "You are not allowed to FXP from here.");
                    }
                }

                if ((!fxpDenied) && (!slowDenied)) {
                    logger.debug("IOException during transfer", ex);
                    response = new CommandResponse(426, "Transfer failed");
                }

                if (isStor) {
                    conn.abortCommand();
                    if (!fxpDenied && !ts.getTransferFile().exists() && !slowDenied) {
                        response = new CommandResponse(426, "Transfer failed, deleting file");
                    }
                }

                response.addComment(ex.getMessage());
            } catch (SlaveUnavailableException e) {
                logger.error("Slave went offline during transfer", e);
                response = new CommandResponse(426, "Slave went offline during transfer");

                if (isStor) {
                    conn.abortCommand();
                    if (!ts.getTransferFile().exists()) {
                        response = new CommandResponse(426, "Slave went offline during transfer, deleting file");
                    }
                }

                response.addComment(e.getLocalizedMessage());
            }

            if (transferEnded && !conn.isAborted()) {
                env = new HashMap<>();
                env.put("bytes", Bytes.formatBytes(status.getTransfered()));
                env.put("speed", Bytes.formatBytes(status.getXferSpeed()) + "/s");
                env.put("seconds", "" + (status.getElapsed() / 1000F));
                env.put("checksum", Checksum.formatChecksum(status.getChecksum()));

                response = new CommandResponse(226, conn.jprintf(_bundle,
                        "transfer.complete", env, request.getUser()));
            }

            // Safety net, make sure response is not null
            if (response == null) {
                logger.error("transfer() did not produce a valid 'response' object, bug!");
                throw new RuntimeException("'response' object in an invalid state");
            }

            response.setObject(CHECKSUM, status == null ? 0L : status.getChecksum());
            response.setObject(TRANSFER_FILE, ts.getTransferFile());
            response.setObject(TRANSFER_SLAVE, ts.getTransferSlave());
            response.setObject(TRANSFER_SLAVE_INET_ADDRESS, ts.getAddress().getAddress());
            response.setObject(TRANSFER_TYPE, ts.getType());
            if (status == null) {
                logger.warn("Something happened during the transfer ({}) that the 'status' object is null, not an issue", ts.getTransferFile());
            } else {
                response.setObject(XFER_STATUS, status);
            }

            if (isStor && transferEnded) {
                try {
                    if (status != null) {
                        if (ts.getResumePosition() == 0) {
                            ts.getTransferFile().setCheckSum(status.getChecksum());
                        } // else, fetch checksum from slave when resume-able uploads are implemented.

                        ts.getTransferFile().setSize(status.getTransfered());
                    }
                    ts.getTransferFile().setLastModified(System.currentTimeMillis());
                    ts.getTransferFile().setXfertime(ts.getElapsed());
                } catch (FileNotFoundException e) {
                    // This is odd as the transfer seems to be successful, however the file seems gone.
                    logger.warn("We have a successful transfer, but the file is gone");
                    // let's just return the response
                }
            }

            if (slowDenied) {
                long transferSpeed = 0L;
                long transferred = 0L;
                if (status != null) {
                    transferSpeed = status.getXferSpeed();
                    transferred = status.getTransfered();
                }
                GlobalContext.getEventService().publish(new SlowTransferEvent(user, ts.getTransferFile(), isStor, conn, request.getObjectLong(MIN_XFER_SPEED), transferSpeed, transferred, ts.getTransferSlave().getName()));
            }

            return response;
        } finally {
            // A simple catch-all to delete any 0-byte uploaded files as these could be left around if
            // settings like delete on abort are disabled
            try {
                if (isStor && ts.getTransferFileCreated() && ts.getTransferFile().getSize() == 0L) {
                    logger.debug("Deleting 0-byte file - ({})", ts.getTransferFile());
                    ts.getTransferFile().deleteUnchecked();
                }
            } catch (FileNotFoundException e) {
                // File already gone which is fine
            }
            logger.debug("finally() - calling reset(conn)");
            reset(conn);
        }
    }

    /* Add separate methods for STOR/RETR which will allow us to hook them separately
     * , for now they will just in turn call the old method but this may change later
     */
    public CommandResponse doRETR(CommandRequest request) {
        return transfer(request);
    }

    public CommandResponse doSTOR(CommandRequest request) {
        return transfer(request);
    }
}
