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
package org.drftpd.master.vfs;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.io.PermissionDeniedException;
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.exceptions.SlaveResponseTimeoutException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.perms.PathPermissionDeniedException;
import org.drftpd.master.vfs.perms.PermissionDecision;
import org.drftpd.slave.exceptions.ObjectNotFoundException;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * @author zubov
 * @version $Id$
 */
public class FileHandle extends InodeHandle implements FileHandleInterface {
    protected static final Logger logger = LogManager.getLogger(FileHandle.class.getName());

    // Checksum scans in progress, so concurrent requests for the same file share one (see getCheckSumFromSlave)
    private static final ConcurrentHashMap<ChecksumRequest, CompletableFuture<Long>> ACTIVE_CHECKSUMS =
            new ConcurrentHashMap<>();

    public FileHandle(String path) {
        super(path);
    }

    @Override
    /**
     * @see org.drftpd.master.vfs.InodleHandle#getInode()
     */
    protected VirtualFileSystemFile getInode() throws FileNotFoundException {
        VirtualFileSystemInode inode = super.getInode();
        if (inode instanceof VirtualFileSystemFile) {
            return (VirtualFileSystemFile) inode;
        }
        throw new ClassCastException("FileHandle object pointing to Inode:"
                + inode);
    }

    /**
     * @return a Set containing the names of the slaves that contain the File.
     * @throws FileNotFoundException
     */
    public Set<String> getSlaveNames() throws FileNotFoundException {
        return new HashSet<>(getInode().getSlaves());
    }

    /**
     * @return a Set containing the slaves that contain the File.
     * @throws FileNotFoundException
     */
    public Set<RemoteSlave> getSlaves() throws FileNotFoundException {
        HashSet<RemoteSlave> slaves = new HashSet<>();
        for (String slave : getInode().getSlaves()) {
            try {
                slaves.add(getGlobalContext().getSlaveManager().getRemoteSlave(
                        slave));
            } catch (ObjectNotFoundException e) {
                getInode().removeSlave(slave);
            }
        }
        return slaves;
    }

    /**
     * @return a filtered Collection containing only the avaiable slaves of
     * the Inode.
     * @throws NoAvailableSlaveException
     * @throws FileNotFoundException
     */
    public Collection<RemoteSlave> getAvailableSlaves()
            throws NoAvailableSlaveException, FileNotFoundException {
        HashSet<RemoteSlave> rslaves = new HashSet<>();
        for (RemoteSlave rslave : getSlaves()) {
            if (rslave.isAvailable()) {
                rslaves.add(rslave);
            }
        }
        if (rslaves.isEmpty()) {
            throw new NoAvailableSlaveException();
        }
        return rslaves;
    }

    /**
     * Removes a slave from the slavelist.
     */
    public void removeSlave(RemoteSlave sourceSlave)
            throws FileNotFoundException {
        getInode().removeSlave(sourceSlave.getName());
    }

    /**
     * @return the first slave of the slave list.
     * @throws FileNotFoundException     if there's no such file.
     * @throws NoAvailableSlaveException if there's no avaiable slave.
     */
    public RemoteSlave getASlaveForFunction() throws FileNotFoundException,
            NoAvailableSlaveException {
        for (RemoteSlave rslave : getAvailableSlaves()) {
            return rslave;
        }
        throw new NoAvailableSlaveException("No slaves are online for file "
                + this);
    }

    /**
     * Like {@link #getASlaveForFunction()}, but skips the given slaves.
     *
     * @param exclude slaves that should not be returned
     * @return an available slave for the file that is not in <tt>exclude</tt>
     * @throws FileNotFoundException     if there's no such file, or every available slave was
     *                                   excluded (they all reported the file as missing)
     * @throws NoAvailableSlaveException if there's no available slave.
     */
    protected RemoteSlave getASlaveForFunction(Set<RemoteSlave> exclude) throws FileNotFoundException,
            NoAvailableSlaveException {
        for (RemoteSlave rslave : getAvailableSlaves()) {
            if (!exclude.contains(rslave)) {
                return rslave;
            }
        }
        if (!exclude.isEmpty()) {
            throw new FileNotFoundException(getPath() + " was not found on any available slave");
        }
        throw new NoAvailableSlaveException("No slaves are online for file "
                + this);
    }

    /**
     * @return the CRC32 of the file.
     * @throws FileNotFoundException     if there's no such file.
     * @throws NoAvailableSlaveException if there's no available slave.
     */
    public long getCheckSum() throws NoAvailableSlaveException,
            FileNotFoundException {
        long checksum = getInode().getChecksum();
        if (checksum == 0L) {
            return getCheckSumFromSlave();
        }
        return checksum;
    }

    /**
     * Changes the CRC32 of the File.
     *
     * @param checksum
     * @throws FileNotFoundException
     */
    public void setCheckSum(long checksum) throws FileNotFoundException {
        VirtualFileSystemFile file = getInode();
        file.setChecksum(checksum);
    }

    /**
     * @return the cached CRC32 of the file.
     * @throws FileNotFoundException if there's no such file.
     */
    public long getCheckSumCached() throws FileNotFoundException {
        return getInode().getChecksum();
    }

    /**
     * @return the CRC32 of the file ignoring the cached value.
     * @throws FileNotFoundException     if there's no such file.
     * @throws NoAvailableSlaveException if there's no available slave.
     */
    public long getCheckSumFromSlave() throws NoAvailableSlaveException,
            FileNotFoundException {
        long size = getSize();
        if (size == 0L) {
            return 0L;
        }
        // Several users or plugins asking for the checksum of the same file at the same time share one scan
        // instead of each making a slave read the whole file again. A new size or mtime means a new scan.
        ChecksumRequest request = new ChecksumRequest(getPath(), size, lastModified());
        CompletableFuture<Long> mine = new CompletableFuture<>();
        CompletableFuture<Long> running = ACTIVE_CHECKSUMS.putIfAbsent(request, mine);
        if (running != null) {
            logger.debug("Joining the checksum scan already running for {}", request.path());
            Runnable hook = joinHook;
            if (hook != null) {
                hook.run();
            }
            return awaitChecksum(request, running, joinWaitMillis());
        }
        try {
            long checksum = fetchChecksumFromSlaves();
            mine.complete(checksum);
            return checksum;
        } catch (FileNotFoundException | NoAvailableSlaveException | RuntimeException | Error e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            // removed as soon as the scan ends: the map only ever holds the scans in progress
            ACTIVE_CHECKSUMS.remove(request, mine);
            // never leave the requests that joined waiting
            mine.completeExceptionally(new NoAvailableSlaveException("Unable to get the checksum of "
                    + request.path()));
        }
    }

    /**
     * Asks the available slaves holding the file for its checksum, each at most once, until one answers. The inode
     * is locked for each attempt, as before, not for the whole walk: a delete, nuke or size change of the file waits
     * for one slave at most, not for every slave in turn.
     */
    private long fetchChecksumFromSlaves() throws NoAvailableSlaveException, FileNotFoundException {
        // Slaves that reported the file as missing
        Set<RemoteSlave> missingOn = new HashSet<>();
        Exception lastFailure = null;
        for (RemoteSlave rslave : getAvailableSlaves()) {
            synchronized (getInode()) {
                // an error from a connection that is gone by now must not drop the slave's new connection
                long generation = rslave.getConnectionGeneration();
                try {
                    long checksum = rslave.getCheckSumForPath(getPath());
                    setCheckSum(checksum);
                    return checksum;
                } catch (FileNotFoundException e) {
                    // The slave does not have the file at this path. This is usually a race with a
                    // delete, nuke, move or wipe of the file, not a fault of the slave, so we must
                    // not set the slave offline for it (see #328). Try the next slave instead; if the
                    // file itself is gone from the VFS, getInode() throws FileNotFoundException.
                    logger.warn("Slave {} reported {} as missing while getting its checksum: {}",
                            rslave.getName(), getPath(), e.getMessage());
                    logger.debug("Slave {} reported {} as missing", rslave.getName(), getPath(), e);
                    missingOn.add(rslave);
                } catch (SlaveResponseTimeoutException e) {
                    // a slow answer (large file, busy disk) is not a broken slave: keep it online
                    logger.warn("Slave {} did not send the checksum of {} in time: {}",
                            rslave.getName(), getPath(), e.getMessage());
                    lastFailure = e;
                } catch (IOException e) {
                    rslave.setOffline(e, generation);
                    lastFailure = e;
                } catch (SlaveUnavailableException e) {
                    lastFailure = e;
                }
            }
        }
        // the file may have been deleted meanwhile: then this throws FileNotFoundException, as before
        getInode();
        // missing only if every slave asked said so: a slave that timed out or failed may still have the file (a
        // slow disk), and reporting it gone could make a rescan drop it
        if (lastFailure == null && !missingOn.isEmpty()) {
            throw new FileNotFoundException(getPath() + " was not found on any available slave");
        }
        throw new NoAvailableSlaveException("Unable to get the checksum of " + getPath()
                + (lastFailure == null || lastFailure.getMessage() == null ? "" : ": " + lastFailure.getMessage()));
    }

    /**
     * How long a request that joined a running scan waits for it: the scan asks each slave once, and each attempt
     * takes at most an index wait and a reply wait, each bounded by the slave timeout. A safety net: the scan
     * normally ends well before, and it always completes the requests that joined it when it ends.
     * A slave timeout of 0 means no limit, as for the reply wait itself: then so is this one.
     *
     * @return the wait in milliseconds, or {@link #NO_JOIN_LIMIT}
     */
    long joinWaitMillis() throws NoAvailableSlaveException, FileNotFoundException {
        long total = 0L;
        for (RemoteSlave rslave : getAvailableSlaves()) {
            int timeout = rslave.getResponseTimeout();
            if (timeout == 0) {
                return NO_JOIN_LIMIT;
            }
            total += 2L * Math.max(0, timeout);
        }
        return total;
    }

    /** {@link #joinWaitMillis()} when a slave waits for its replies without limit. */
    static final long NO_JOIN_LIMIT = Long.MAX_VALUE;

    private static long awaitChecksum(ChecksumRequest request, CompletableFuture<Long> running, long waitMillis)
            throws NoAvailableSlaveException, FileNotFoundException {
        try {
            return waitMillis == NO_JOIN_LIMIT ? running.get() : running.get(waitMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new NoAvailableSlaveException("Timed out after " + waitMillis
                    + " ms waiting for the checksum scan of " + request.path());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NoAvailableSlaveException("Interrupted while waiting for the checksum of " + request.path());
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof FileNotFoundException fnf) {
                throw fnf;
            }
            if (cause instanceof NoAvailableSlaveException nase) {
                throw nase;
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new NoAvailableSlaveException("Unable to get the checksum of " + request.path() + ": " + cause);
        }
    }

    private record ChecksumRequest(String path, long size, long lastModified) {
    }

    // Run by a request that joins a running scan, just before it starts waiting. For tests.
    static volatile Runnable joinHook;

    /** Number of checksum scans in progress. For tests. */
    static int activeChecksumScans() {
        return ACTIVE_CHECKSUMS.size();
    }

    /**
     * Add a slave to the slave list.
     *
     * @param destinationSlave
     * @throws FileNotFoundException if there's no such file.
     */
    public void addSlave(RemoteSlave destinationSlave)
            throws FileNotFoundException {
        getInode().addSlave(destinationSlave.getName());
    }

    /**
     * Adds a slave that just received this file by a copy from another slave (job manager, archive): a remerge of
     * that slave whose listing predates the copy keeps it on the file.
     *
     * @throws FileNotFoundException if there's no such file.
     */
    public void addSlaveAfterCopy(RemoteSlave destinationSlave) throws FileNotFoundException {
        getInode().addSlaveAfterCopy(destinationSlave.getName());
    }

    /**
     * @return the xfertime.
     * @throws FileNotFoundException if there's no such file.
     */
    public long getXfertime() throws FileNotFoundException {
        return getInode().getXfertime();
    }

    /**
     * Sets the xfertime of this file
     *
     * @throws FileNotFoundException if there's no such file.
     */
    public void setXfertime(long x) throws FileNotFoundException {
        getInode().setXfertime(x);
    }

    /**
     * The end of the upload, for the statistics. Not the modification time, which MFMT can set to any time: the
     * creation time is the start of the upload, or the time on the slave's disk for a remerged file.
     */
    @Override
    public long uploadTime() throws FileNotFoundException {
        return creationTime() + getXfertime();
    }

    public boolean isUploading() throws FileNotFoundException {
        return getInode().isUploading();
    }

    public boolean isDownloading() throws FileNotFoundException {
        return getInode().isDownloading();
    }

    public boolean isTransferring() throws FileNotFoundException {
        return getInode().isTransferring();
    }

    /**
     * @return true if an upload of this file to the given slave has not finished yet
     */
    public boolean isUploadingTo(RemoteSlave rslave) throws FileNotFoundException {
        return getInode().isUploadingTo(rslave.getName());
    }

    /**
     * @return when (master clock) the given slave last received this file while a remerge was open (end of an upload
     * to it, or {@link #addSlaveAfterCopy}), 0 if unknown
     */
    public long getReceivedAt(RemoteSlave rslave) throws FileNotFoundException {
        return getInode().getReceivedAt(rslave.getName());
    }

    public void abortTransfers(String reason) throws FileNotFoundException {
        getInode().abortTransfers(reason);
    }

    public void abortUploads(String reason) throws FileNotFoundException {
        getInode().abortUploads(reason);
    }

    public void abortDownloads(String reason) throws FileNotFoundException {
        getInode().abortDownloads(reason);
    }

    /**
     * @return true if there's an avaiable slave for the file or
     * false if there isn't.
     */
    public boolean isAvailable() throws FileNotFoundException {
        try {
            return !getAvailableSlaves().isEmpty();
        } catch (NoAvailableSlaveException e) {
            return false;
        }
    }

    /**
     * Returns the size of the file in bytes
     */
    public long getSize() throws FileNotFoundException {
        return getInode().getSize();
    }

    /**
     * Changes the size of the file.
     *
     * @param size
     * @throws FileNotFoundException
     */
    public void setSize(long size) throws FileNotFoundException {
        getInode().setSize(size);
        getInode().commit();
    }

    /**
     * Checks if the user may change the modification time of this file: hidden path, then 'filetimeown' for the
     * owner or 'filetime' for the others (perms.conf). Without a matching line nobody may.
     *
     * @throws FileNotFoundException     if it doesn't exist or is hidden from the user.
     * @throws PermissionDeniedException if the user is not allowed to change the time.
     */
    public void checkFileTimePermission(User user) throws FileNotFoundException, PermissionDeniedException {
        if (user == null) {
            throw new PermissionDeniedException("User cannot be null");
        }

        checkHiddenPath(this, user);

        // filetimeown > filetime, as for deleteown and renameown
        String type = user.getName().equals(getUsername()) ? "filetimeown" : "filetime";
        PermissionDecision decision = getVFSPermissions().checkPathPermissionDecision(type, user, this);
        if (!decision.allowed()) {
            throw new PathPermissionDeniedException("You are not allowed to change the time of " + getPath(), decision);
        }
    }

    @Override
    public boolean isDirectory() {
        return false;
    }

    @Override
    public boolean isFile() {
        return true;
    }

    @Override
    public boolean isLink() {
        return false;
    }

    @Override
    public void deleteUnchecked() throws FileNotFoundException {
        synchronized (getInode()) {
            abortTransfers("File " + getPath() + " is being deleted");
            getInode().recordDeleted();
            for (RemoteSlave rslave : getSlaves()) {
                rslave.simpleDelete(getPath());
            }
            super.deleteUnchecked();
        }
    }
}
