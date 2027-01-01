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

import org.drftpd.common.vfs.CaseInsensitiveTreeMap;
import org.drftpd.slave.exceptions.FileExistsException;

import java.io.FileNotFoundException;
import java.lang.ref.SoftReference;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;


/**
 * Lowest representation of a directory.<br>
 * This class deals directly w/ the actual VFS and should not be used
 * outside the of the VirtualFileSystem part.
 *
 * @see org.drftpd.master.vfs.DirectoryHandle
 */
public class VirtualFileSystemDirectory extends VirtualFileSystemInode {

    protected long _size = 0;
    private final transient TreeMap<String, SoftReference<VirtualFileSystemInode>> _files =
            new CaseInsensitiveTreeMap<String, SoftReference<VirtualFileSystemInode>>();
    private boolean _placeHolderLastModified;
    private Map<String, Integer> _slaveRefCounts = new TreeMap<>();
    // Names renamed, moved out of or deleted from this directory while a remerge was open, and when (master clock). Not saved,
    // null when empty, see RemergeWindows
    private transient TreeMap<String, Long> _movedAway;

    public VirtualFileSystemDirectory(String user, String group) {
        super(user, group);
    }

    protected VirtualFileSystemDirectory(String user, String group, boolean placeHolderLastModified) {
        super(user, group);
        _placeHolderLastModified = placeHolderLastModified;
    }

    /**
     * Add another inode to the directory tree.
     *
     * @param inode
     */
    protected synchronized void addChild(VirtualFileSystemInode inode, boolean updateLastModified) {
        _files.put(inode.getName(), new SoftReference<>(
                inode));
        if (_movedAway != null) {
            // the name is in use again, a listing that has it is not about the inode that moved away
            _movedAway.remove(inode.getName());
            if (_movedAway.isEmpty()) {
                _movedAway = null;
            }
        }
        if (updateLastModified &&
                (getLastModified() < inode.getLastModified() || _placeHolderLastModified)) {
            setLastModified(inode.getLastModified());
        }
        // the modification time of a file can be any time since MFMT: it must not make the directory look old
        long created = inode.isFile() ? inode.getCreationTime()
                : Math.min(inode.getCreationTime(), inode.getLastModified());
        if (getCreationTime() > created) {
            setCreationTime(created);
        }
        addSize(inode.getSize());
        addChildSlaveRefCounts(inode, inode.getSlaveRefCounts());
    }

    protected synchronized void addSize(long l) {
        if (l != 0L) {
            _size = clampSize(getSize() + l, l);
            getParent().addSize(l);
            commit();
            getVFS().notifySizeChanged(this, _size);
        }
    }

    /**
     * Safety net: a directory size can never be negative. If the bookkeeping would make it negative
     * the size is out of sync with the children (SITE FIXSIZE recalculates it), so log it and use 0.
     */
    protected long clampSize(long newSize, long change) {
        if (newSize < 0L) {
            logger.warn("Size of {} would become negative ({} after a change of {}), setting it to 0;"
                    + " run SITE FIXSIZE to recalculate it", getPath(), newSize, change);
            return 0L;
        }
        return newSize;
    }

    /**
     * Create a directory inside the current Directory.
     *
     * @param name
     * @param user
     * @param group
     * @throws FileExistsException if this directory already exists.
     */
    public synchronized void createDirectory(String name, String user,
                                             String group) throws FileExistsException {
        createDirectory(name, user, group, false);
    }

    /**
     * Create a directory inside the current Directory.
     *
     * @param name
     * @param user
     * @param group
     * @param placeHolderLastModified
     * @throws FileExistsException if this directory already exists.
     */
    protected synchronized void createDirectory(String name, String user,
                                                String group, boolean placeHolderLastModified) throws FileExistsException {
        if (_files.containsKey(name)) {
            throw new FileExistsException("An object named " + name
                    + " already exists in " + getPath());
        }
        VirtualFileSystemDirectory inode = createDirectoryRaw(name, user, group, placeHolderLastModified);

        getVFS().notifyInodeCreated(inode);
    }

    /**
     * Do not use this method unless you REALLY know what you're doing. This
     * method should only be used in two cases, in the createDirectory(string,
     * string, string) method of this class and in VirtualFileSystem.loadInode()
     *
     * @param name
     * @param user
     * @param group
     * @return the created directory
     */
    protected VirtualFileSystemDirectory createDirectoryRaw(String name, String user, String group) {
        return createDirectoryRaw(name, user, group, false);
    }

    /**
     * Do not use this method unless you REALLY know what you're doing. This
     * method should only be used in two cases, in the createDirectory(string,
     * string, string) method of this class and in VirtualFileSystem.loadInode()
     *
     * @param name
     * @param user
     * @param group
     * @param placeHolderLastModified
     * @return the created directory
     */
    protected VirtualFileSystemDirectory createDirectoryRaw(String name, String user,
                                                            String group, boolean placeHolderLastModified) {
        VirtualFileSystemDirectory inode = new VirtualFileSystemDirectory(user,
                group, placeHolderLastModified);
        inode.setName(name);
        inode.setParent(this);
        inode.inodeLoadCompleted();
        inode.commit();
        addChild(inode, !placeHolderLastModified);
        logger.info("createDirectory({})", inode);

        return inode;
    }

    /**
     * Create a file inside the current directory.
     *
     * @param name
     * @param user
     * @param group
     * @param initialSlave
     * @throws FileExistsException if this file already exists.
     */
    public synchronized void createFile(String name, String user, String group,
                                        String initialSlave) throws FileExistsException {
        createFile(name, user, group, initialSlave, 0L, false, 0L);
    }

    /**
     * Create a file inside the current directory.
     *
     * @param name
     * @param user
     * @param group
     * @param initialSlave
     * @param size
     * @throws FileExistsException if this file already exists.
     */
    public synchronized void createFile(String name, String user, String group,
                                        String initialSlave, long size) throws FileExistsException {
        createFile(name, user, group, initialSlave, 0L, false, size);
    }

    /**
     * Create a file inside the current directory.
     *
     * @param name
     * @param user
     * @param group
     * @param initialSlave
     * @param lastModified
     * @param setLastModified
     * @param size
     * @throws FileExistsException if this file already exists.
     */
    protected synchronized void createFile(String name, String user, String group,
                                           String initialSlave, long lastModified, boolean setLastModified, long size) throws FileExistsException {
        if (_files.containsKey(name)) {
            throw new FileExistsException(name + " already exists");
        }
        VirtualFileSystemInode inode = new VirtualFileSystemFile(user, group,
                size, initialSlave);
        inode.setName(name);
        inode.setParent(this);
        if (setLastModified) {
            if (inode.getCreationTime() > lastModified) {
                inode.setCreationTime(lastModified);
            }
            inode.setLastModified(lastModified);
        }
        inode.commit();
        inode.inodeLoadCompleted();
        addChild(inode, true);
        commit();
        logger.info("createFile({})", inode);

        getVFS().notifyInodeCreated(inode);
    }

    /**
     * Create a link inside the current directory.
     *
     * @param name
     * @param target
     * @param user
     * @param group
     * @throws FileExistsException if this link already exists.
     */
    public synchronized void createLink(String name, String target,
                                        String user, String group) throws FileExistsException {
        if (_files.containsKey(name)) {
            throw new FileExistsException(name + " already exists");
        }
        VirtualFileSystemInode inode = new VirtualFileSystemLink(user, group,
                target);
        inode.setName(name);
        inode.setParent(this);
        inode.commit();
        inode.inodeLoadCompleted();
        addChild(inode, true);
        commit();
        logger.info("createLink({})", inode);

        getVFS().notifyInodeCreated(inode);
    }

    /**
     * @return a Set containing all inode names inside this directory.
     */
    public synchronized Set<String> getInodeNames() {
        return new HashSet<>(_files.keySet());
    }

    /**
     * @return a set containing all Inode objects inside this directory.
     */
    public Set<InodeHandle> getInodes() {
        HashSet<InodeHandle> set = new HashSet<>();
        String path = getPath() + (getPath().equals("/") ? "" : VirtualFileSystem.separator);
        // not dynamically called for efficiency
        HashSet<String> inodeKeys = null;
        synchronized (this) {
            inodeKeys = new HashSet<>(_files.keySet());
        }
        for (String inodeName : inodeKeys) {
            VirtualFileSystemInode inode = null;
            try {
                inode = getInodeByName(inodeName);
            } catch (FileNotFoundException e) {
                // This entry is already removed from the REAL _files Set, but we're iterating over a copy
                continue;
            }
            if (inode.isDirectory()) {
                set.add(new DirectoryHandle(path + inodeName));
            } else if (inode.isFile()) {
                set.add(new FileHandle(path + inodeName));
            } else if (inode.isLink()) {
                set.add(new LinkHandle(path + inodeName));
            }
        }
        return set;

    }

    /**
     * @param name
     * @return VirtualFileSystemInode object if 'name' exists on the dir.
     * @throws FileNotFoundException
     */
    protected VirtualFileSystemInode getInodeByName(String name)
            throws FileNotFoundException {
        name = VirtualFileSystem.fixPath(name);
        if (name.startsWith(VirtualFileSystem.separator)) {
            return VirtualFileSystem.getVirtualFileSystem().getInodeByPath(name);
        }
        if (name.contains(VirtualFileSystem.separator)) {
            return VirtualFileSystem.getVirtualFileSystem().getInodeByPath(
                    getPath() + VirtualFileSystem.separator + name);
        }
        if (name.equals("..")) {
            return getParent();
        }
        if (name.equals(".")) {
            return this;
        }
        VirtualFileSystemInode inode = null;
        synchronized (this) {
            if (!_files.containsKey(name)) {
                throw new FileNotFoundException("FileNotFound: " + name + " does not exist");
            }
            SoftReference<VirtualFileSystemInode> sf = _files.get(name);
            if (sf != null) {
                inode = sf.get();
            }
            if (inode == null) {
                // The next line is so that we load the file from disk using the casing of the name
                // stored against the parent directory not the casing passed by the caller
                name = _files.ceilingKey(name);
                inode = getVFS().loadInode(
                        getPath() + VirtualFileSystem.separator + name);
                inode.setParent(this);
                // _files.remove(name);
                // Map instance replaces what is previously there with put()
                _files.put(name, new SoftReference<>(inode));
            }
        }
        return inode;
    }

    /**
     * Records that the inode with this name was renamed, moved out of or deleted from this directory at the given
     * time (master clock), until a new inode takes the name. A slave's listing of this directory taken before still has
     * the name: the remerge uses this record not to create it again.
     */
    protected void recordMovedAway(String name, long movedAt) {
        // only while a remerge is open: a listing older than the move can only come from one
        if (!RemergeWindows.track(this)) {
            return;
        }
        synchronized (this) {
            if (_movedAway == null) {
                _movedAway = new CaseInsensitiveTreeMap<>();
            }
            _movedAway.put(name, movedAt);
        }
        if (!RemergeWindows.track(this)) {
            // the last open remerge ended meanwhile
            dropMovedAwayBefore(Long.MAX_VALUE);
        }
    }

    /**
     * Drops the moved-away records older than the given time (master clock).
     *
     * @return true if records are left
     */
    synchronized boolean dropMovedAwayBefore(long time) {
        if (_movedAway == null) {
            return false;
        }
        _movedAway.values().removeIf(movedAt -> movedAt < time);
        if (_movedAway.isEmpty()) {
            _movedAway = null;
        }
        return _movedAway != null;
    }

    /**
     * @return true if this directory holds moved-away records (tests)
     */
    synchronized boolean hasMovedAwayRecords() {
        return _movedAway != null;
    }

    /**
     * @return when (master clock) the inode with this name was renamed, moved out of or deleted from this directory, 0 if not since
     * the master started or if a new inode took the name since
     */
    public synchronized long getMovedAwayAt(String name) {
        if (_movedAway == null) {
            return 0L;
        }
        Long movedAt = _movedAway.get(name);
        return movedAt == null ? 0L : movedAt;
    }

    /**
     * Remove the inode from the directory tree.
     *
     * @param child
     */
    protected synchronized void removeChild(VirtualFileSystemInode child) {
        if (!_files.containsKey(child.getName())) {
            // Already removed, its size must not be subtracted again
            logger.warn("removeChild({}) called for a child that is not in {}, ignoring", child.getName(), getPath());
            return;
        }
        SoftReference<VirtualFileSystemInode> ref = _files.get(child.getName());
        VirtualFileSystemInode current = ref == null ? null : ref.get();
        if (current != null && current != child) {
            // A different inode now has this name (the child was removed and a new one was created)
            logger.warn("removeChild({}) called with a stale inode for {}, ignoring", child.getName(), getPath());
            return;
        }
        addSize(-child.getSize());
        removeChildSlaveRefCounts(child, child.getSlaveRefCounts());
        removeMissingChild(child.getName());
    }

    /**
     * Changes the directory tree.
     *
     * @param files
     */
    public synchronized void setFiles(String[] files) {
        for (String file : files) {
            _files.put(file, null);
        }
    }

    @Override
    public String toString() {
        return "Directory" + super.toString();
    }

    @Override
    public long getSize() {
        return _size;
    }

    @Override
    public void setSize(long l) {
        if (_size != l) {
            _size = l;
            if (isInodeLoaded()) {
                commit();
                getVFS().notifySizeChanged(this, _size);
            }
        }
    }

    public boolean getPlaceHolderLastModified() {
        return _placeHolderLastModified;
    }

    public void setPlaceHolderLastModified(boolean placeHolderLastModified) {
        _placeHolderLastModified = placeHolderLastModified;
    }

    public synchronized void removeMissingChild(String name) {
        if (_files.remove(name) != null) {
            setLastModified(System.currentTimeMillis());
            commit();
        }
    }

    @Override
    public void setLastModified(long modified) {
        if (isInodeLoaded()) {
            _placeHolderLastModified = false;
        }
        super.setLastModified(modified);
    }

    protected synchronized void compareAndUpdateLastModified(long lastModified) {
        if (getLastModified() < lastModified || _placeHolderLastModified) {
            setLastModified(lastModified);
        }
    }

    /**
     * @return a copy of the slave reference counts of this directory, changing it does not change
     * the counts of this directory.
     */
    public Map<String, Integer> getSlaveRefCounts() {
        synchronized (_slaveRefCounts) {
            return new TreeMap<>(_slaveRefCounts);
        }
    }

    public void setSlaveRefCounts(Map<String, Integer> slaveRefCounts) {
        Map<String, Integer> normalized = normalizeSlaveRefCounts(slaveRefCounts);
        synchronized (_slaveRefCounts) {
            _slaveRefCounts.clear();
            _slaveRefCounts.putAll(normalized);
        }
    }

    @Override
    public void inodeLoadCompleted() {
        // Directories saved before slave ref counts were plain Integers store them as AtomicInteger,
        // and json-io may also read numbers back as Long: convert everything to Integer once loaded.
        synchronized (_slaveRefCounts) {
            Map<String, Integer> normalized = normalizeSlaveRefCounts(_slaveRefCounts);
            _slaveRefCounts.clear();
            _slaveRefCounts.putAll(normalized);
        }
        super.inodeLoadCompleted();
    }

    /**
     * Returns a copy of the given counts with every value converted to Integer, whatever Number type
     * it was deserialized as. Entries that are not positive are dropped, as a slave cannot hold a
     * negative or zero number of files.
     */
    static Map<String, Integer> normalizeSlaveRefCounts(Map<String, ?> counts) {
        Map<String, Integer> normalized = new TreeMap<>();
        if (counts == null) {
            return normalized;
        }
        for (Map.Entry<String, ?> entry : counts.entrySet()) {
            Object value = entry.getValue();
            if (!(value instanceof Number)) {
                logger.warn("Ignoring slave ref count for slave {} with unexpected value {}", entry.getKey(), value);
                continue;
            }
            int count = ((Number) value).intValue();
            if (count > 0) {
                normalized.put(entry.getKey(), count);
            } else if (count < 0) {
                logger.warn("Ignoring negative slave ref count {} for slave {}", count, entry.getKey());
            }
        }
        return normalized;
    }

    /**
     * Adds delta to the count for slave, removing the entry when it reaches 0.
     * Must be called while holding the _slaveRefCounts lock.
     */
    private void adjustSlaveRefCount(String slave, int delta) {
        int newCount = _slaveRefCounts.getOrDefault(slave, 0) + delta;
        if (newCount > 0) {
            _slaveRefCounts.put(slave, newCount);
        } else {
            if (newCount < 0) {
                logger.warn("Ref count for slave {} on {} went negative ({}), removing it, run SITE FIXSLAVECOUNT to rebuild the counts", slave, getPath(), newCount);
            }
            _slaveRefCounts.remove(slave);
        }
    }

    protected void addChildSlaveRefCounts(VirtualFileSystemInode childInode, Map<String, Integer> childRefCounts) {
        if (!childRefCounts.isEmpty()) {
            synchronized (_slaveRefCounts) {
                for (Map.Entry<String, Integer> refEntry : childRefCounts.entrySet()) {
                    adjustSlaveRefCount(refEntry.getKey(), refEntry.getValue());
                }
            }
            if (!isRoot()) {
                getParent().addChildSlaveRefCounts(childInode, childRefCounts);
            }
        }
        commit();
    }

    protected void removeChildSlaveRefCounts(VirtualFileSystemInode childInode, Map<String, Integer> childRefCounts) {
        if (!childRefCounts.isEmpty()) {
            synchronized (_slaveRefCounts) {
                for (Map.Entry<String, Integer> refEntry : childRefCounts.entrySet()) {
                    if (!_slaveRefCounts.containsKey(refEntry.getKey())) {
                        // Shouldn't happen since we're removing a child, therefore we should have
                        // counts for the slaves referenced by the child
                        logger.error("Removing child {} from {} child contained a count of {} for slave {} but the slave has no count against this directory", childInode.getPath(), getPath(), refEntry.getValue(), refEntry.getKey());
                        continue;
                    }
                    adjustSlaveRefCount(refEntry.getKey(), -refEntry.getValue());
                }
            }
            if (!isRoot()) {
                getParent().removeChildSlaveRefCounts(childInode, childRefCounts);
            }
        }
        commit();
    }

    protected void incrementSlaveRefCount(String slave) {
        synchronized (_slaveRefCounts) {
            adjustSlaveRefCount(slave, 1);
        }
        if (!isRoot()) {
            getParent().incrementSlaveRefCount(slave);
        }
        commit();
    }

    protected void decrementSlaveRefCount(String slave) {
        synchronized (_slaveRefCounts) {
            if (_slaveRefCounts.containsKey(slave)) {
                adjustSlaveRefCount(slave, -1);
            } else {
                logger.warn("Decrementing ref count for slave {} on {} but the slave has no count against this directory, skipping", slave, getPath());
            }
        }
        if (!isRoot()) {
            getParent().decrementSlaveRefCount(slave);
        }
        commit();
    }

    protected boolean isRoot() {
        return false;
    }

    protected int getRefCountForSlave(String slave) {
        synchronized (_slaveRefCounts) {
            return _slaveRefCounts.getOrDefault(slave, 0);
        }
    }

    protected void recalcSlaveRefCounts() {
        TreeMap<String, Integer> updCounts = new TreeMap<>();
        for (InodeHandle inode : getInodes()) {
            if (inode.isDirectory()) {
                try {
                    ((DirectoryHandle) inode).recalcSlaveRefCounts();
                } catch (FileNotFoundException e) {
                    // Dir has been deleted, skip it
                    continue;
                }
            }
            try {
                // Integers are immutable, so a child's counts can no longer be modified through this map
                for (Map.Entry<String, Integer> entry : inode.getSlaveRefCounts().entrySet()) {
                    updCounts.merge(entry.getKey(), entry.getValue(), Integer::sum);
                }
            } catch (FileNotFoundException e) {
                // Inode has been deleted, skip it
            }
        }
        synchronized (_slaveRefCounts) {
            _slaveRefCounts.clear();
            _slaveRefCounts.putAll(updCounts);
        }
        commit();
    }
}
