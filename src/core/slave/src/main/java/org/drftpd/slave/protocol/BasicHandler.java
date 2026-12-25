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
package org.drftpd.slave.protocol;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.exceptions.AsyncResponseException;
import org.drftpd.common.exceptions.TransferDeniedException;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.common.network.InetAddressUtils;
import org.drftpd.common.network.PassiveConnection;
import org.drftpd.common.slave.ConnectInfo;
import org.drftpd.common.slave.LightRemoteInode;
import org.drftpd.common.slave.SystemInfo;
import org.drftpd.common.slave.TransferIndex;
import org.drftpd.common.slave.TransferStatus;
import org.drftpd.common.util.BindAddressList;
import org.drftpd.slave.Slave;
import org.drftpd.slave.network.*;
import org.drftpd.slave.vfs.Root;
import org.drftpd.slave.vfs.RootCollection;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Basic operations handling.
 *
 * @author fr0w
 * @author zubov
 * @author mog
 * @version $Id$
 */
public class BasicHandler extends AbstractHandler {
    private static final Logger logger = LogManager.getLogger(BasicHandler.class);

    // The following variables are static as they are used to signal between
    // remerging and the pause/resume functions, due to the way the handler
    // map works these are run against separate object instances.
    private static final AtomicBoolean remergePaused = new AtomicBoolean(false);
    private static final AtomicBoolean _remerging = new AtomicBoolean(false);
    private static final AtomicBoolean _warnedNoFamily = new AtomicBoolean(false);
    private static final Object remergeWaitObj = new Object();

    public BasicHandler(SlaveProtocolCentral central) {
        super(central);
    }

    @Override
    public String getProtocolName() {
        return "BasicProtocol";
    }

    // TODO check this.
    // ABORT
    public AsyncResponse handleAbort(AsyncCommandArgument ac) {
        TransferIndex ti = new TransferIndex(Integer.parseInt(ac.getArgsArray()[0]));

        Map<TransferIndex, Transfer> transfers = getSlaveObject().getTransferMap();

        if (!transfers.containsKey(ti)) {
            return null;
        }

        Transfer t = transfers.get(ti);
        t.abort(ac.getArgsArray()[1]);
        return new AsyncResponse(ac.getIndex());
    }

    // CONNECT
    public AsyncResponse handleConnect(AsyncCommandArgument ac) {
        // "ip:port"; split at the last colon, IPv6 addresses contain colons themselves
        String[] data;
        try {
            data = InetAddressUtils.splitHostPort(ac.getArgsArray()[0]);
        } catch (IllegalArgumentException e) {
            return new AsyncResponseException(ac.getIndex(), e);
        }
        boolean encrypted = ac.getArgsArray()[1].equals("true");
        boolean useSSLClientHandshake = ac.getArgsArray()[2].equals("true");
        InetAddress address;

        try {
            address = InetAddress.getByName(data[0]);
        } catch (UnknownHostException e1) {
            return new AsyncResponseException(ac.getIndex(), e1);
        }

        int port = Integer.parseInt(data[1]);
        // The first address of bind.data.ip in the client's family is bound when the transfer connects. If there is
        // none only that transfer fails: an exception as the answer to CONNECT would set the slave offline
        Transfer t = new Transfer(new ActiveConnection(encrypted ? getSlaveObject().getSSLContext() : null,
                new InetSocketAddress(address, port), useSSLClientHandshake, getSlaveObject().getDataBindIPs()),
                getSlaveObject(), new TransferIndex());

        getSlaveObject().addTransfer(t);

        return new AsyncResponseTransfer(ac.getIndex(), new ConnectInfo(port, t.getTransferIndex(), t.getTransferStatus()));
    }

    // DELETE
    public AsyncResponse handleDelete(AsyncCommandArgument ac) {
        try {
            getSlaveObject().delete(ac.getArgs());
            sendResponse(new AsyncResponseDiskStatus(getSlaveObject().getDiskStatus()));
            return new AsyncResponse(ac.getIndex());
        } catch (IOException e) {
            return new AsyncResponseException(ac.getIndex(), e);
        }
    }

    // LISTEN
    public AsyncResponse handleListen(AsyncCommandArgument ac) {
        String[] data = ac.getArgs().split(":");
        boolean encrypted = data[0].equals("true");
        boolean useSSLClientMode = data[1].equals("true");
        PassiveConnection c;

        try {
            // chosen before a port is taken, so a refused listen holds none. The IOException tells the master to use
            // another slave, this one stays online
            InetAddress bindIP = passiveBindIP(getSlaveObject().getDataBindIPs(), data.length > 2 ? data[2] : null);
            c = new PassiveConnection(encrypted ? getSlaveObject().getSSLContext() : null,
                    getSlaveObject().getPortRange(), useSSLClientMode, bindIP);

        } catch (IOException e) {
            return new AsyncResponseException(ac.getIndex(), e);
        }

        Transfer t = new Transfer(c, getSlaveObject(), new TransferIndex());
        getSlaveObject().addTransfer(t);
        // release the listener if the client never starts the transfer
        // (only when passive.listener.timeout.seconds is set, disabled by default)
        t.expireUnusedListenerAfter(getSlaveObject().getPassiveListenerTimeoutSeconds(), TimeUnit.SECONDS);

        return new AsyncResponseTransfer(ac.getIndex(), new ConnectInfo(c.getLocalPort(), t.getTransferIndex(), t.getTransferStatus()));
    }

    /**
     * The local address of a passive listener (RFC 0008 phase 3): the first address of bind.data.ip in the family of
     * the address that the master announces to the client.
     * <p>
     * One address in bind.ip with bind.data.ip unset is used whatever the family, as before the role keys existed: a
     * relay in front of the slave may translate between IPv6 and IPv4.
     *
     * @param addresses the addresses of bind.data.ip, or of bind.ip when it is unset
     * @param family    the third field of the listen command, "1" (IPv4) or "2" (IPv6); null when the master sent none:
     *                  the first address is used then, as before
     * @return the address to bind, null for all interfaces
     * @throws IOException when there is no address of that family, or the field can't be read
     */
    static InetAddress passiveBindIP(BindAddressList addresses, String family) throws IOException {
        if (!addresses.isList() && !"bind.data.ip".equals(addresses.getKey())) {
            return addresses.first();
        }
        if (family == null) {
            if (addresses.hasBothFamilies() && _warnedNoFamily.compareAndSet(false, true)) {
                logger.warn("The master did not say if the client uses IPv4 or IPv6, so passive listeners use the"
                        + " first address of {} ({}). The master is older than this slave, or the pasv_addr of this"
                        + " slave does not resolve there. Logged once", addresses.getKey(), addresses.toText());
            }
            return addresses.first();
        }
        return switch (family) {
            case "1" -> addresses.forFamily(InetAddressUtils.AF_INET);
            case "2" -> addresses.forFamily(InetAddressUtils.AF_INET6);
            default -> throw new IOException("Unknown address family in the listen command: " + family);
        };
    }

    // MAXPATH
    public AsyncResponse handleMaxpath(AsyncCommandArgument ac) {
        int maxPathLength = getSlaveObject().getMaxPathLength();
        return new AsyncResponseMaxPath(ac.getIndex(), maxPathLength);
    }

    // PING
    public AsyncResponse handlePing(AsyncCommandArgument ac) {
        return new AsyncResponse(ac.getIndex());
    }

    // RECEIVE
    public AsyncResponse handleReceive(AsyncCommandArgument ac) {
        char type = ac.getArgsArray()[0].charAt(0);
        long position = Long.parseLong(ac.getArgsArray()[1]);
        TransferIndex transferIndex = new TransferIndex(Integer.parseInt(ac.getArgsArray()[2]));
        String inetAddress = ac.getArgsArray()[3];
        String path = ac.getArgsArray()[4];
        String fileName = path.substring(path.lastIndexOf("/") + 1);
        String dirName = path.substring(0, path.lastIndexOf("/"));
        long minSpeed = Long.parseLong(ac.getArgsArray()[5]);
        long maxSpeed = Long.parseLong(ac.getArgsArray()[6]);
        Transfer t = getSlaveObject().getTransfer(transferIndex);
        if (t == null) {
            return missingTransferResponse(ac, transferIndex, "receive");
        }
        t.setMinSpeed(minSpeed);
        t.setMinSpeedGrace(graceArgument(ac.getArgsArray()));
        t.setMaxSpeed(maxSpeed);
        getSlaveObject().sendResponse(new AsyncResponse(ac.getIndex())); // return calling thread on master
        try {
            return new AsyncResponseTransferStatus(t.receiveFile(dirName, type, fileName, position, inetAddress));
        } catch (IOException | TransferDeniedException e) {
            return new AsyncResponseTransferStatus(new TransferStatus(transferIndex, e));
        }
    }

    /*
     * The optional 8th argument of "send" and "receive": milliseconds before the minimum speed is checked
     */
    static long graceArgument(String[] args) {
        return args.length > 7 ? Long.parseLong(args[7]) : 0L;
    }

    // REMERGE PAUSE
    public AsyncResponse handleRemergePause(AsyncCommandArgument ac) {
        remergePaused.set(true);
        return new AsyncResponse(ac.getIndex());
    }

    // REMERGE RESUME
    public AsyncResponse handleRemergeResume(AsyncCommandArgument ac) {
        remergePaused.set(false);
        synchronized (remergeWaitObj) {
            remergeWaitObj.notifyAll();
        }
        return new AsyncResponse(ac.getIndex());
    }

    /* REMERGE
     * args array:
     * 0: path (string)
     * 1: partialRemerge (boolean)
     * 2: skipAgeCutoff (long)
     * 3: masterTime (long)
     * 4: instantOnline (boolean)
     */
    public AsyncResponse handleRemerge(AsyncCommandArgument ac) {
        if (!_remerging.compareAndSet(false, true)) {
            logger.warn("Received remerge request while we are remerging");
            return new AsyncResponseException(ac.getIndex(), new Exception("Already remerging"));
        }
        try {
            // Slave Protocol central calls this with a dedicated thread which we give the lowest possible priority
            Thread.currentThread().setPriority(Thread.MIN_PRIORITY);

            // Get the arguments for this command
            String[] argsArray = ac.getArgsArray();
            // "/", or the directory SITE REMERGE was run in
            String basePath = argsArray[0];
            boolean instantOnline = Boolean.parseBoolean(argsArray[4]);
            boolean partialRemerge = Boolean.parseBoolean(argsArray[1]) && !getSlaveObject().ignorePartialRemerge() && !instantOnline;
            long skipAgeCutoff = 0L; // We only care for the value the master gave us if we are partial remerging (see below)
            long masterTime = Long.parseLong(argsArray[3]);

            // Based on the input decide the remerge situation on our end and report back
            String remergeDecision = "Unexpected situation encountered in handleRemerge, please report";
            if (partialRemerge) {
                skipAgeCutoff = Long.parseLong(argsArray[2]);

                if (skipAgeCutoff != Long.MIN_VALUE) {
                    skipAgeCutoff += System.currentTimeMillis() - masterTime;
                }
                Date cutoffDate = new Date(skipAgeCutoff);
                remergeDecision = "Instant online: disabled, Partial remerge: enabled. skipping all files last modified before " + cutoffDate.toString() + ".";
            } else if (instantOnline) {
                remergeDecision = "Instant online: enabled, Partial remerge: disabled. Remerging in background.";
            } else {
                remergeDecision = "Instant online: disabled, Partial remerge: disabled. Remerging in foreground.";
            }
            logger.info(remergeDecision);
            sendResponse(new AsyncResponseSiteBotMessage(remergeDecision));

            logger.debug("Remerging start");

            var roots = getSlaveObject().getRoots().getRootList();

            Map<String, Root.DirectoryContent> inodeTree = new HashMap<>();
            for (Root root : roots) {
                logger.debug("Getting file list for root {}", root);
                try {
                    root.getAllInodes(basePath, inodeTree, () -> !getSlaveObject().isOnline(),
                            problem -> sendResponse(new AsyncResponseSiteBotMessage(problem)));
                } catch (IOException e) {
                    // one bad root does not stop the remerge of the others
                    logger.error("Error listing root {}", root, e);
                    sendResponse(new AsyncResponseSiteBotMessage("Error listing root " + root.getPath()));
                }
            }

            String baseKey = Root.treeKey(basePath);
            if (!inodeTree.containsKey(baseKey)) {
                // no root has it: sent empty so that the master drops this slave from what it had there, as the
                // threaded remerge did
                inodeTree.put(baseKey, null);
            }

            // DirectoryHandle.remerge() on the master needs every subdirectory to be known before the listing of
            // its parent: deepest directories first
            List<String> dirs = new ArrayList<>(inodeTree.keySet());
            Map<String, Long> depths = new HashMap<>();
            for (String dir : dirs) {
                depths.put(dir, dir.chars().filter(ch -> ch == File.separatorChar).count());
            }
            dirs.sort(Comparator.comparing((String dir) -> depths.get(dir)).reversed()
                    .thenComparing(String.CASE_INSENSITIVE_ORDER));

            final long cutoff = skipAgeCutoff;
            for (String dir : dirs) {
                // each listing is built when it is sent and the directory dropped, to keep less in memory
                Root.DirectoryContent dirContent = inodeTree.remove(dir);
                if (dirContent == null) {
                    if (!partialRemerge) {
                        sendResponse(new AsyncResponseRemerge(basePath, new ArrayList<>(), 0L));
                    }
                    continue;
                }

                // Create a list of inodes sorted by name only, case insensitive: DirectoryHandle.remerge() on the
                // master walks it side by side with the VFS directory sorted that way. Directories first would make
                // it drop every file that sorts before a subdirectory and create it again without owner and CRC.
                List<LightRemoteInode> sortedInodes = new ArrayList<>(dirContent.inodes.size());
                dirContent.inodes.forEach((name, attr) -> sortedInodes.add(new LightRemoteInode(name, "drftpd",
                        "drftpd", attr.isDirectory(), attr.lastModifiedTime().toMillis(), attr.size())));
                sortedInodes.sort(Comparator.comparing(LightRemoteInode::getName, String.CASE_INSENSITIVE_ORDER));

                long lastModified = dirContent.dirAttributes.lastModifiedTime().toMillis();
                // A file rewritten in place does not change the time of its directory: a directory is skipped only
                // when neither it nor anything in it changed after the cutoff, as the threaded remerge did
                if (partialRemerge && lastModified <= cutoff
                        && sortedInodes.stream().allMatch(inode -> inode.lastModified() <= cutoff)) {
                    logger.trace("Partial remerge skipping {}, lastModified {} <= cutoff {}", dir, lastModified,
                            cutoff);
                    continue;
                }
                AsyncResponseRemerge remergeItem = new AsyncResponseRemerge(dir.isEmpty() ? "/" : dir, sortedInodes,
                        lastModified);

                while (remergePaused.get() && getSlaveObject().isOnline()) {
                    logger.debug("Remerging paused, sleeping");
                    synchronized (remergeWaitObj) {
                        try {
                            remergeWaitObj.wait(1000);
                        } catch (InterruptedException e) {
                            // Either we have been woken properly in which case we will exit the
                            // loop or we have not in which case we will wait again.
                        }
                    }
                }

                if (!getSlaveObject().isOnline()) {
                    // Slave has shut down, no need to continue with remerge
                    return null;
                }

                logger.trace("Sending {} to the master", remergeItem.getPath());
                sendResponse(remergeItem);
            }

            logger.debug("Remerging done");
            return new AsyncResponse(ac.getIndex());
        } catch (Throwable e) {
            logger.error("Exception during merging", e);
            sendResponse(new AsyncResponseSiteBotMessage("Exception during merging"));

            return new AsyncResponseException(ac.getIndex(), e);
        } finally {
            _remerging.set(false);
        }
    }

    // RENAME
    public AsyncResponse handleRename(AsyncCommandArgument ac) {
        String from = ac.getArgsArray()[0];
        String toDir = ac.getArgsArray()[1];
        String toFile = ac.getArgsArray()[2];

        try {
            getSlaveObject().rename(from, toDir, toFile);
            return new AsyncResponse(ac.getIndex());
        } catch (IOException e) {
            return new AsyncResponseException(ac.getIndex(), e);
        }
    }

    // SEND
    public AsyncResponse handleSend(AsyncCommandArgument ac) {
        char type = ac.getArgsArray()[0].charAt(0);
        long position = Long.parseLong(ac.getArgsArray()[1]);
        TransferIndex transferIndex = new TransferIndex(Integer.parseInt(ac.getArgsArray()[2]));
        String inetAddress = ac.getArgsArray()[3];
        String path = ac.getArgsArray()[4];
        long minSpeed = Long.parseLong(ac.getArgsArray()[5]);
        long maxSpeed = Long.parseLong(ac.getArgsArray()[6]);
        Transfer t = getSlaveObject().getTransfer(transferIndex);
        if (t == null) {
            return missingTransferResponse(ac, transferIndex, "send");
        }
        t.setMinSpeed(minSpeed);
        t.setMinSpeedGrace(graceArgument(ac.getArgsArray()));
        t.setMaxSpeed(maxSpeed);
        sendResponse(new AsyncResponse(ac.getIndex()));

        // calling thread on master
        try {
            return new AsyncResponseTransferStatus(t.sendFile(path, type, position, inetAddress));
        } catch (IOException | TransferDeniedException e) {
            return new AsyncResponseTransferStatus(new TransferStatus(t
                    .getTransferIndex(), e));
        }
    }

    /**
     * A send or receive for a transfer this slave no longer has (its connection already timed out or was aborted):
     * answered like a transfer that failed at once, the command is acknowledged and a final status with the error
     * follows. It used to throw a NullPointerException, which the master treats as a fatal slave error.
     */
    private AsyncResponse missingTransferResponse(AsyncCommandArgument ac, TransferIndex transferIndex,
                                                  String operation) {
        logger.warn("Ignoring {} for transfer {}: the transfer no longer exists", operation, transferIndex);
        sendResponse(new AsyncResponse(ac.getIndex()));
        return new AsyncResponseTransferStatus(new TransferStatus(transferIndex,
                new IOException("Transfer " + transferIndex + " no longer exists on the slave")));
    }

    // CHECKSUM
    public AsyncResponse handleChecksum(AsyncCommandArgument ac) {
        try {
            return new AsyncResponseChecksum(ac.getIndex(), getSlaveObject().checkSum(ac.getArgs()));
        } catch (IOException e) {
            return new AsyncResponseException(ac.getIndex(), e);
        }
    }

    // SHUTDOWN
    public AsyncResponse handleShutdown(AsyncCommandArgument ac) {
        logger.info("The master has requested that I shutdown");
        getSlaveObject().shutdown();
        System.exit(0);
        return null;
    }

    // CHECK SSL
    public AsyncResponse handleCheckSSL(AsyncCommandArgument ac) {
        return new AsyncResponseSSLCheck(ac.getIndex(), getSlaveObject().getSSLContext() != null);
    }

    // SYSINFO
    public AsyncResponse handleSysinfo(AsyncCommandArgument ac) {
        List<String> rootPaths = new ArrayList<>();
        RootCollection roots = getSlaveObject().getRoots();
        if (roots != null) {
            for (Iterator<Root> it = roots.iterator(); it.hasNext(); ) {
                rootPaths.add(it.next().getPath());
            }
        }
        return new AsyncResponseSystemInfo(ac.getIndex(), SystemInfo.collect(Slave.VERSION, rootPaths));
    }
}
