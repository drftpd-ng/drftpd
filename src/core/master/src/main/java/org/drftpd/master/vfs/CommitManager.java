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

package org.drftpd.master.vfs;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.util.PropertyHelper;
import org.drftpd.master.GlobalContext;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.locks.ReentrantLock;

/**
 * This classes handle all XML commits.
 * The main purpose of having this is to avoid serializing the same object tons of times,
 * even if its data was not changed.
 *
 * @author zubov
 * @version $Id$
 */
public class CommitManager {

    private static final Logger logger = LogManager.getLogger(CommitManager.class);

    private static CommitManager _instance;

    /**
     * Writes of one object are serialized: the commit thread and writeImmediately() callers (FTP connection
     * threads) could otherwise write the same file at the same time, and on Windows one of the two atomic
     * replaces then fails with "access denied". Striped by identity, so the locks never touch the objects' own
     * monitors (no new lock ordering with the VFS or user code).
     */
    private static final ReentrantLock[] WRITE_LOCKS = new ReentrantLock[64];

    static {
        for (int i = 0; i < WRITE_LOCKS.length; i++) {
            WRITE_LOCKS[i] = new ReentrantLock();
        }
    }

    /**
     * The queued objects, oldest first, each mapped to itself; guarded by its own monitor. A map, so that looking an
     * object up does not walk the queue: every change of an inode looks up the inode and its parents, and a remerge
     * queues every file of a slave within the commit delay.
     */
    private final Map<CommitableWrapper, CommitableWrapper> _commitQueue;
    private boolean _isStarted;
    private volatile boolean _drainQueue;
    private Thread _commitThread;

    /**
     * This class is a Singleton, see {@link #getCommitManager()}: only tests create another one.
     */
    CommitManager() {
        _commitQueue = new LinkedHashMap<>();
    }

    /**
     * @return the unique CommitManager instance, creating the instance if it does not exist yet.
     */
    public static CommitManager getCommitManager() {
        if (_instance == null) {
            _instance = new CommitManager();
        }
        return _instance;
    }

    /**
     * Starts the {@link CommitHandler}.
     *
     * @throws IllegalStateException if the thread has already started.
     */
    public void start() {
        if (_isStarted) {
            throw new IllegalStateException("The CommitManager is already started");
        }

        _isStarted = true;
        _commitThread = new Thread(new CommitHandler());
        _commitThread.start();
    }

    /**
     * Get the state of the internal thread
     */
    public Thread.State getThreadState() {
        return _commitThread.getState();
    }

    /**
     * Adds a {@link Commitable} object to the commit queue.
     * If the object itself (not an equal one) is already present on the queue, this call is just ignored.
     *
     * @param object The Commitable object
     */
    public void add(Commitable object) {
        CommitableWrapper cw = new CommitableWrapper(object);
        synchronized (_commitQueue) {
            _commitQueue.putIfAbsent(cw, cw);
        }
    }

    /**
     * Writes the requested {@link Commitable} object immediately and bypasses the queue
     *
     * @param object The Commitable object
     */
    public void writeImmediately(Commitable object) {
        ClassLoader prevCL = Thread.currentThread().getContextClassLoader();
        writeCommitable(object);
        Thread.currentThread().setContextClassLoader(prevCL);
    }

    /**
     * Remove a {@link Commitable} object from the queue
     *
     * @param object The Commitable object
     * @return true if the object was removed from the CommitQueue, false otherwise.
     */
    public boolean remove(Commitable object) {
        if (object == null) return false;
        synchronized (_commitQueue) {
            // Only reports a removal if this call removed it: the commit thread may have just done so
            return _commitQueue.remove(new CommitableWrapper(object)) != null;
        }
    }

    /**
     * @param object
     * @return true if the object is present on the CommitQueue, false otherwise.
     */
    public boolean contains(Commitable object) {
        if (object == null) return false;

        synchronized (_commitQueue) {
            return _commitQueue.containsKey(new CommitableWrapper(object));
        }
    }

    /**
     * @return the number of outstanding objects to commit.
     * Counted from the queue itself: a separate counter drifted (and could go negative) when the commit
     * thread and {@link #remove(Commitable)} removed the same entry at the same time and both sides
     * decremented. The shutdown code waits on this value.
     */
    public int getQueueSize() {
        synchronized (_commitQueue) {
            return _commitQueue.size();
        }
    }

    /**
     * Forces the immediate write of a (@link Commitable) if present in the commit queue.
     *
     * @param object
     */
    public void flushImmediate(Commitable object) {
        if (contains(object)) {
            ClassLoader prevCL = Thread.currentThread().getContextClassLoader();
            writeCommitable(object);
            Thread.currentThread().setContextClassLoader(prevCL);
        }
    }

    /**
     * Instructs the commitmanager to write all queued items regardless of age, this cannot
     * be undone and is used only when the process enters shutdown mode.
     */
    public void enableQueueDrain() {
        _drainQueue = true;
        // Wakeup the commit thread incase it is sleeping
        if (_commitThread != null) {
            _commitThread.interrupt();
        }
    }

    private long getCommitDelay() {
        Properties cfg = GlobalContext.getConfig().getMainProperties();
        try {
            return Long.parseLong(PropertyHelper.getProperty(cfg, "disk.commit.delay", "10000"));
        } catch (NumberFormatException e) {
        }
        return 10000;
    }

    private void processAllLoop() {
        while (true) {
            long delay = getCommitDelay();
            long time = System.currentTimeMillis() - delay;
            boolean written = writeQueued(time);

            if (_drainQueue && written && getQueueSize() > 0) {
                // shutting down: what was queued during this pass does not wait for the next one
                continue;
            }

            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
            }
        }
    }

    /**
     * Writes what was queued before the given time, or everything when the queue is drained.
     *
     * @return whether anything was written
     */
    boolean writeQueued(long time) {
        List<CommitableWrapper> queued;
        synchronized (_commitQueue) {
            queued = new ArrayList<>(_commitQueue.values());
        }
        boolean written = false;
        for (CommitableWrapper cw : queued) {
            // not one that was removed since: a deleted inode must not be written again
            if ((cw.getTime() < time || _drainQueue) && isQueued(cw) && writeCommitable(cw.getCommitable())) {
                written = true;
                synchronized (_commitQueue) {
                    // the object can have been removed and queued again while it was written: that entry stays
                    if (isQueued(cw)) {
                        _commitQueue.remove(cw);
                    }
                }
            }
        }
        return written;
    }

    /** Whether this very entry is still queued, not a later one of the same object. */
    private boolean isQueued(CommitableWrapper cw) {
        synchronized (_commitQueue) {
            return _commitQueue.get(cw) == cw;
        }
    }

    static ReentrantLock writeLockFor(Commitable item) {
        return WRITE_LOCKS[(System.identityHashCode(item) & 0x7fffffff) % WRITE_LOCKS.length];
    }

    private boolean writeCommitable(Commitable item) {
        ReentrantLock lock = writeLockFor(item);
        lock.lock();
        try {
            item.writeToDisk();
            return true;
        } catch (Exception e) {
            logger.error("Error writing object to disk - {}", item.descriptiveName(), e);
        } finally {
            lock.unlock();
        }
        return false;
    }

    /**
     * Creates a wrapping object for the Commitable object and current time.
     */
    private static class CommitableWrapper {
        private final Commitable _object;
        private final long _time;

        private CommitableWrapper(Commitable object) {
            _object = object;
            _time = System.currentTimeMillis();
        }

        public Commitable getCommitable() {
            return _object;
        }

        public long getTime() {
            return _time;
        }

        /**
         * Matches the very same object only, not an equal one: inodes are equal when they have the same path,
         * so a file deleted and uploaded again (or a directory removed and created again) within the commit
         * delay found the deleted inode still queued, and the new one was never queued and never written.
         * The same goes for a stale inode removing the entry of a new one with the same path.
         */
        @Override
        public boolean equals(Object obj) {
            return obj instanceof CommitableWrapper cw && cw._object == _object;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(_object);
        }
    }

    private class CommitHandler implements Runnable {

        private CommitHandler() {
        }

        public void run() {
            Thread.currentThread().setName("CommitHandler");
            processAllLoop();
        }
    }
}
