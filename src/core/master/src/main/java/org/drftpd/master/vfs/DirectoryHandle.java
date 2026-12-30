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
import org.drftpd.common.io.PermissionDeniedException;
import org.drftpd.common.slave.LightRemoteInode;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.perms.PathPermissionDeniedException;
import org.drftpd.master.vfs.perms.PermissionDecision;
import org.drftpd.slave.exceptions.FileExistsException;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.*;


/**
 * @author zubov
 * @version $Id$
 */
public class DirectoryHandle extends InodeHandle implements DirectoryHandleInterface {
    protected static final Logger logger = LogManager.getLogger(DirectoryHandle.class.getName());

    public DirectoryHandle(String path) {
        super(path);
    }

    public boolean collisionhandle() {
        return GlobalContext.getConfig().getMainProperties().getProperty("delete.collision.files", "true").equals("true");
    }

    /**
     * @param reason
     * @throws FileNotFoundException if this Directory does not exist
     */
    public void abortAllTransfers(String reason) throws FileNotFoundException {
        for (FileHandle file : getFilesUnchecked()) {
            try {
                file.abortTransfers(reason);
            } catch (FileNotFoundException e) {
            }
        }
    }

    /**
     * Returns a DirectoryHandle for a possibly non-existant directory in this path
     * No verification to its existence is made
     *
     * @param name
     * @return
     */
    public DirectoryHandle getNonExistentDirectoryHandle(String name) {
        // There are more than one use cases here
        // We can be in the root and still pass a absolute path

        // First we check if the path starts with the expected separator and then asume absolute path
        if (name.startsWith(VirtualFileSystem.separator)) {
            // absolute path, easy to handle
            return new DirectoryHandle(name);
        }
        // If we are in root and we did not present an absolute path we add the root here
        if (isRoot()) {
            // We are at the root, file must start with a single separator
            return new DirectoryHandle(VirtualFileSystem.separator + name);
        }
        // path must be relative
        return new DirectoryHandle(getPath() + VirtualFileSystem.separator + name);
    }

    /**
     * Returns a LinkHandle for a possibly non-existant directory in this path
     * No verification to its existence is made
     *
     * @param name
     * @return
     */
    public LinkHandle getNonExistentLinkHandle(String name) {
        return new LinkHandle(getPath() + VirtualFileSystem.separator + name);
    }

    @Override
    public VirtualFileSystemDirectory getInode() throws FileNotFoundException {
        VirtualFileSystemInode inode = super.getInode();
        if (inode instanceof VirtualFileSystemDirectory) {
            return (VirtualFileSystemDirectory) inode;
        }
        throw new ClassCastException("DirectoryHandle object pointing to Inode:" + inode);
    }

    /**
     * @return all InodeHandles inside this dir.
     * @throws FileNotFoundException
     */
    public Set<InodeHandle> getInodeHandles(User user) throws FileNotFoundException {
        Set<InodeHandle> inodes = getInodeHandlesUnchecked();

        for (Iterator<InodeHandle> iter = inodes.iterator(); iter.hasNext(); ) {
            InodeHandle inode = iter.next();
            try {
                checkHiddenPath(inode, user);
            } catch (FileNotFoundException e) {
                // file is hidden or a race just happened.
                iter.remove();
            }
        }

        return inodes;
    }

    /**
     * @return all InodeHandles inside this dir.
     * @throws FileNotFoundException
     */
    public Set<InodeHandle> getInodeHandlesUnchecked() throws FileNotFoundException {
        return getInode().getInodes();
    }

    public ArrayList<FileHandle> getAllFilesRecursiveUnchecked() {
        ArrayList<FileHandle> files = new ArrayList<>();
        try {
            for (InodeHandle inode : getInodeHandlesUnchecked()) {
                if (inode.isFile()) {
                    files.add((FileHandle) inode);
                } else if (inode.isDirectory()) {
                    files.addAll(((DirectoryHandle) inode).getAllFilesRecursiveUnchecked());
                }
            }
        } catch (FileNotFoundException e) {
            // oh well, we just won't have any files to add
        }
        return files;
    }

    /**
     * This method *does* check for hidden paths.
     *
     * @return a set containing only the files of this dir.
     * (no links or directories included.)
     * @throws FileNotFoundException
     */
    public Set<FileHandle> getFiles(User user) throws FileNotFoundException {
        return getFilesUnchecked(getInodeHandles(user));
    }

    /**
     * This method *does* check for hidden paths.
     *
     * @return a sorted set containing only the files of this dir.
     * (no links or directories included.)
     * @throws FileNotFoundException
     */
    public Set<FileHandle> getSortedFiles(User user) throws FileNotFoundException {
        ArrayList<InodeHandle> sortedInodes = new ArrayList<>(getInodeHandles(user));
        sortedInodes.sort(VirtualFileSystem.INODE_HANDLE_CASE_INSENSITIVE_COMPARATOR);
        return getFilesUnchecked(sortedInodes);
    }

    /**
     * This method does not check for hidden paths.
     *
     * @return a set containing only the files of this dir.
     * (no links or directories included.)
     * @throws FileNotFoundException
     */
    public Set<FileHandle> getFilesUnchecked() throws FileNotFoundException {
        return getFilesUnchecked(getInodeHandlesUnchecked());
    }

    /**
     * This method does not check for hidden paths.
     *
     * @return a sorted set containing only the files of this dir.
     * (no links or directories included.)
     * @throws FileNotFoundException
     */
    public Set<FileHandle> getSortedFilesUnchecked() throws FileNotFoundException {
        ArrayList<InodeHandle> sortedInodes = new ArrayList<>(getInodeHandlesUnchecked());
        sortedInodes.sort(VirtualFileSystem.INODE_HANDLE_CASE_INSENSITIVE_COMPARATOR);
        return getFilesUnchecked(sortedInodes);
    }

    private Set<FileHandle> getFilesUnchecked(Collection<InodeHandle> inodes) {
        Set<FileHandle> set = new LinkedHashSet<>();
        // only the given inodes: getFiles(user) and getSortedFiles(user) pass the visible ones, in order
        for (InodeHandle handle : inodes) {
            if (handle instanceof FileHandle) {
                set.add((FileHandle) handle);
            }
        }
        return set;
    }

    /**
     * .
     * This method *does* check for hiddens paths.
     *
     * @return a set containing only the directories of this dir. (no links or files included.)
     * @throws FileNotFoundException
     */
    public Set<DirectoryHandle> getDirectories(User user) throws FileNotFoundException {
        return getDirectoriesUnchecked(getInodeHandles(user));
    }

    /**
     * .
     * This method *does* check for hiddens paths.
     *
     * @return a sorted set containing only the directories of this dir. (no links or files included.)
     * @throws FileNotFoundException
     */
    public Set<DirectoryHandle> getSortedDirectories(User user) throws FileNotFoundException {
        ArrayList<InodeHandle> sortedInodes = new ArrayList<>(getInodeHandles(user));
        sortedInodes.sort(VirtualFileSystem.INODE_HANDLE_CASE_INSENSITIVE_COMPARATOR);
        return getDirectoriesUnchecked(sortedInodes);
    }

    /**
     * This method does not check for hiddens paths.
     *
     * @return a set containing only the directories of this dir. (no links or files included.)
     * @throws FileNotFoundException
     */
    public Set<DirectoryHandle> getDirectoriesUnchecked() throws FileNotFoundException {
        return getDirectoriesUnchecked(getInodeHandlesUnchecked());
    }

    /**
     * This method does not check for hiddens paths.
     *
     * @return a sorted set containing only the directories of this dir. (no links or files included.)
     * @throws FileNotFoundException
     */
    public Set<DirectoryHandle> getSortedDirectoriesUnchecked() throws FileNotFoundException {
        ArrayList<InodeHandle> sortedInodes = new ArrayList<>(getInodeHandlesUnchecked());
        sortedInodes.sort(VirtualFileSystem.INODE_HANDLE_CASE_INSENSITIVE_COMPARATOR);
        return getDirectoriesUnchecked(sortedInodes);
    }

    /**
     * This method iterates through the given Collection, removing non-Directory objects.
     *
     * @return a set containing only the directories of this dir. (no links or files included.)
     * @throws FileNotFoundException
     */
    private Set<DirectoryHandle> getDirectoriesUnchecked(Collection<InodeHandle> inodes)
            throws FileNotFoundException {
        Set<DirectoryHandle> set = new LinkedHashSet<>();

        for (InodeHandle handle : inodes) {
            if (handle instanceof DirectoryHandle) {
                set.add((DirectoryHandle) handle);
            }
        }
        return set;
    }

    /**
     * This method *does* check for hiddens paths.
     *
     * @return a set containing only the links of this dir.
     * (no directories or files included.)
     * @throws FileNotFoundException
     */
    public Set<LinkHandle> getLinks(User user) throws FileNotFoundException {
        return getLinksUnchecked(getInodeHandles(user));
    }

    /**
     * This method *does* check for hiddens paths.
     *
     * @return a sorted set containing only the links of this dir.
     * (no directories or files included.)
     * @throws FileNotFoundException
     */
    public Set<LinkHandle> getSortedLinks(User user) throws FileNotFoundException {
        ArrayList<InodeHandle> sortedInodes = new ArrayList<>(getInodeHandles(user));
        sortedInodes.sort(VirtualFileSystem.INODE_HANDLE_CASE_INSENSITIVE_COMPARATOR);
        return getLinksUnchecked(sortedInodes);
    }

    /**
     * This method does not check for hiddens paths.
     *
     * @return a set containing only the links of this dir.
     * (no directories or files included.)
     * @throws FileNotFoundException
     */
    public Set<LinkHandle> getLinksUnchecked() throws FileNotFoundException {
        return getLinksUnchecked(getInodeHandlesUnchecked());
    }

    /**
     * This method does not check for hiddens paths.
     *
     * @return a sorted set containing only the links of this dir.
     * (no directories or files included.)
     * @throws FileNotFoundException
     */
    public Set<LinkHandle> getSortedLinksUnchecked() throws FileNotFoundException {
        ArrayList<InodeHandle> sortedInodes = new ArrayList<>(getInodeHandlesUnchecked());
        sortedInodes.sort(VirtualFileSystem.INODE_HANDLE_CASE_INSENSITIVE_COMPARATOR);
        return getLinksUnchecked(sortedInodes);
    }

    private Set<LinkHandle> getLinksUnchecked(Collection<InodeHandle> inodes) {
        Set<LinkHandle> set = new LinkedHashSet<>();
        for (InodeHandle handle : inodes) {
            if (handle instanceof LinkHandle) {
                set.add((LinkHandle) handle);
            }
        }
        return set;
    }

    /**
     * This method *does* check for hiddens paths.
     *
     * @return true if the dir has offline files.
     * @throws FileNotFoundException
     */
    public boolean hasOfflineFiles(User user) throws FileNotFoundException {
        return getOfflineFiles(user).size() != 0;
    }

    /**
     * This method does not check for hidden paths.
     *
     * @return true if the dir has offline files.
     * @throws FileNotFoundException
     */
    public boolean hasOfflineFilesUnchecked() throws FileNotFoundException {
        return getOfflineFilesUnchecked().size() != 0;
    }

    /**
     * This method *does* check for hiddens paths.
     *
     * @return a set containing only the offline files of this dir.
     * @throws FileNotFoundException
     */
    private Set<FileHandle> getOfflineFiles(User user) throws FileNotFoundException {
        Set<FileHandle> allFiles = user == null ? getFilesUnchecked() : getFiles(user);
        Set<FileHandle> offlineFiles = new LinkedHashSet<>(allFiles.size());

        for (FileHandle file : allFiles) {
            if (!file.isAvailable())
                offlineFiles.add(file);
        }

        return offlineFiles;
    }

    /**
     * This method does not check for hidden paths.
     *
     * @return a set containing only the offline files of this dir.
     * @throws FileNotFoundException
     */
    private Set<FileHandle> getOfflineFilesUnchecked() throws FileNotFoundException {
        return getOfflineFiles(null);
    }

    /**
     * @param name
     * @throws FileNotFoundException
     */
    public InodeHandle getInodeHandle(String name, User user) throws FileNotFoundException {
        InodeHandle inode = getInodeHandleUnchecked(name);

        checkHiddenPath(inode, user);

        return inode;
    }

    public InodeHandle getInodeHandleUnchecked(String name) throws FileNotFoundException {
        VirtualFileSystemInode inode = getInode().getInodeByName(name);
        if (inode.isDirectory()) {
            return new DirectoryHandle(inode.getPath());
        } else if (inode.isFile()) {
            return new FileHandle(inode.getPath());
        } else if (inode.isLink()) {
            return new LinkHandle(inode.getPath());
        }
        throw new IllegalStateException(
                "Not a directory, file, or link -- punt");
    }

    public DirectoryHandle getDirectory(String name, User user)
            throws FileNotFoundException, ObjectNotValidException {
        DirectoryHandle dir = getDirectoryUnchecked(name);

        checkHiddenPath(dir, user);

        return dir;
    }

    public DirectoryHandle getDirectoryUnchecked(String name)
            throws FileNotFoundException, ObjectNotValidException {
        if (name.equals(VirtualFileSystem.separator)) {
            return new DirectoryHandle("/");
        }
        logger.debug("getDirectory({})", name);
        // the parent of the root is the root itself, as in any shell
        if (name.equals("..")) {
            return isRoot() ? this : getParent();
        } else if (name.startsWith("../")) {
            // strip off the ../
            return (isRoot() ? this : getParent()).getDirectoryUnchecked(name.substring(3));
        } else if (name.equals(".")) {
            return this;
        } else if (name.startsWith("./")) {
            return getDirectoryUnchecked(name.substring(2));
        }

        InodeHandle handle = getInodeHandleUnchecked(name);
        if (handle.isDirectory()) {
            return (DirectoryHandle) handle;
        }
        if (handle.isLink()) {
            return ((LinkHandle) handle).getTargetDirectoryUnchecked();
        }
        throw new ObjectNotValidException(name + " is not a directory");
    }

    public FileHandle getFile(String name, User user) throws FileNotFoundException, ObjectNotValidException {
        FileHandle file = getFileUnchecked(name);

        // the file itself too, not only its directory: a privpath rule can hide a single file
        checkHiddenPath(file, user);

        return file;
    }

    public FileHandle getFileUnchecked(String name) throws FileNotFoundException,
            ObjectNotValidException {
        InodeHandle handle = getInodeHandleUnchecked(name);
        if (handle.isFile()) {
            return (FileHandle) handle;
        } else if (handle.isLink()) {
            LinkHandle link = (LinkHandle) handle;
            return link.getTargetFileUnchecked();
        }
        throw new ObjectNotValidException(name + " is not a file");
    }

    public LinkHandle getLink(String name, User user) throws FileNotFoundException,
            ObjectNotValidException {
        LinkHandle link = getLinkUnchecked(name);

        checkHiddenPath(link.getTargetInode(user), user);

        return link;
    }

    public LinkHandle getLinkUnchecked(String name) throws FileNotFoundException,
            ObjectNotValidException {
        InodeHandle handle = getInodeHandleUnchecked(name);
        if (handle.isLink()) {
            return (LinkHandle) handle;
        }
        throw new ObjectNotValidException(name + " is not a link");
    }

    private void createRemergedFile(LightRemoteInode lrf, RemoteSlave rslave,
                                    boolean collision) throws FileExistsException, FileNotFoundException {
        String name = lrf.getName();
        if (collision) {
            name = lrf.getName() + ".collision." + rslave.getName();
            rslave.simpleRename(getPath() + lrf.getPath(), getPath(), name);
        }
        FileHandle newFile = createFileUnchecked(name, "drftpd", "drftpd",
                rslave, lrf.lastModified(), true, lrf.length());
        newFile.setCheckSum(0);
        if (rslave.remergeChecksums() && lrf.length() != 0L) {
            rslave.putCRCQueue(newFile);
        }
    }

    public void collisionHandler(LightRemoteInode lrf, RemoteSlave rslave) {
        rslave.simpleDelete(getPath() + lrf.getPath());
    }

    /**
     * True if the remerge must leave the slave on this inode although the slave's listing does not match it: the
     * listing may have been taken before the inode was created, renamed or uploaded on the slave. That is the case
     * when it was created or renamed/moved after the remerge started, for a file whose upload to this slave ended,
     * or which was copied to this slave from another one, after the remerge started (during an instant remerge, or
     * during a manual remerge), or whose upload to this slave is still running. The next remerge reconciles it. Only times of the master clock are used: the modification time of a
     * file can come from the slave's clock (remerged files), and transfers on other slaves say nothing about this
     * slave's copy.
     */
    private boolean keepSlaveDuringRemerge(InodeHandle inode, RemoteSlave remoteSlave, long remergeStartedAt)
            throws FileNotFoundException {
        if (remergeStartedAt > 0L) {
            long created = inode.creationTime();
            // the creation time is set by the master, at most lowered to the slave's time for remerged files; a
            // time in the future (clock step) is not trusted
            if (created >= remergeStartedAt && created <= System.currentTimeMillis()) {
                logger.debug("[{}][{}] Keeping the slave on {}: created after the remerge started", getPath(),
                        remoteSlave.getName(), inode.getPath());
                return true;
            }
            // a rename keeps the creation time: a listing of the new parent can predate the move as well. A moved
            // directory is not walked, like a new one
            if (duringRemerge(inode.getInode().getMovedAt(), remergeStartedAt)) {
                logger.debug("[{}][{}] Keeping the slave on {}: moved after the remerge started", getPath(),
                        remoteSlave.getName(), inode.getPath());
                return true;
            }
        }
        if (!inode.isFile()) {
            // the modification time of a directory follows its content and the slaves' listings, its files are
            // checked one by one instead
            return false;
        }
        FileHandle file = (FileHandle) inode;
        if (remergeStartedAt > 0L && file.getReceivedAt(remoteSlave) >= remergeStartedAt) {
            // an upload to it ended, or a copy from another slave (job manager, archive) added it
            logger.debug("[{}][{}] Keeping the slave on {}: uploaded or copied to it after the remerge started",
                    getPath(), remoteSlave.getName(), inode.getPath());
            return true;
        }
        if (file.isUploadingTo(remoteSlave)) {
            logger.debug("[{}][{}] Keeping the slave on {}: an upload to it is running", getPath(),
                    remoteSlave.getName(), inode.getPath());
            return true;
        }
        return false;
    }

    /**
     * @return true if the given master time is set, not before the remerge started and not in the future
     */
    private static boolean duringRemerge(long time, long remergeStartedAt) {
        return remergeStartedAt > 0L && time >= remergeStartedAt && time <= System.currentTimeMillis();
    }

    /**
     * True if a name the slave listed in this directory, which the VFS does not have, was renamed, moved away or
     * deleted after the remerge started: the listing predates that, and the slave's copy is under the new name now
     * or gone.
     */
    private boolean movedAwayDuringRemerge(String name, long remergeStartedAt) {
        if (remergeStartedAt <= 0L) {
            return false;
        }
        try {
            return duringRemerge(getInode().getMovedAwayAt(name), remergeStartedAt);
        } catch (FileNotFoundException e) {
            return false;
        }
    }

    /**
     * True if this directory, which the VFS does not have, or one of its parents was renamed, moved away or deleted
     * after the remerge started: the slave's listing of it predates that.
     */
    private boolean pathMovedAwayDuringRemerge(long remergeStartedAt) {
        if (remergeStartedAt <= 0L) {
            return false;
        }
        String child = getPath();
        while (!child.equals(VirtualFileSystem.separator)) {
            String parent = VirtualFileSystem.stripLast(child);
            try {
                VirtualFileSystemInode inode = VirtualFileSystem.getVirtualFileSystem().getInodeByPath(parent);
                return inode.isDirectory() && duringRemerge(
                        ((VirtualFileSystemDirectory) inode).getMovedAwayAt(VirtualFileSystem.getLast(child)),
                        remergeStartedAt);
            } catch (FileNotFoundException e) {
                child = parent;
            }
        }
        return false;
    }

    /**
     * {@link #removeSlaveFromUnlisted}, for an inode that can be gone by now: when several slaves remerge at the same
     * time, each of them removes itself, and the last one deletes the file. That is no reason to take this slave
     * offline.
     */
    private void removeSlaveForRemerge(InodeHandle inode, RemoteSlave remoteSlave, long remergeStartedAt)
            throws FileNotFoundException {
        try {
            removeSlaveFromUnlisted(inode, remoteSlave, remergeStartedAt);
        } catch (UnreadableInodeException e) {
            throw e;
        } catch (FileNotFoundException e) {
            logger.debug("[{}][{}] {} is already gone", getPath(), remoteSlave.getName(), inode.getPath());
        }
    }

    /**
     * {@link InodeHandle#removeSlave(RemoteSlave)} for an inode the slave did not list, except for what
     * {@link #keepSlaveDuringRemerge} keeps. A directory is walked the same way as by
     * {@link #removeSlave(RemoteSlave)}, so the files kept inside it keep the slave as well.
     */
    private void removeSlaveFromUnlisted(InodeHandle inode, RemoteSlave remoteSlave, long remergeStartedAt)
            throws FileNotFoundException {
        if (keepSlaveDuringRemerge(inode, remoteSlave, remergeStartedAt)) {
            return;
        }
        if (!inode.isDirectory()) {
            inode.removeSlave(remoteSlave);
            return;
        }
        DirectoryHandle dir = (DirectoryHandle) inode;
        if (dir.getInode().getRefCountForSlave(remoteSlave.getName()) == 0) {
            return;
        }
        boolean empty = dir.isEmptyUnchecked();
        for (InodeHandle child : dir.getInodeHandlesUnchecked()) {
            removeSlaveForRemerge(child, remoteSlave, remergeStartedAt);
        }
        if (!empty && dir.isEmptyUnchecked()) { // if it wasn't empty before, but is now, delete it
            dir.deleteUnchecked();
        }
    }

    /**
     * The slave sends every directory before its parent, so a directory it names here was in the VFS and is gone
     * again, for example because another slave's remerge removed the last file in it. Nothing is lost by going on:
     * its files, if any, come with its own listing. This must not take the slave offline.
     */
    private void logUnknownDirectory(LightRemoteInode source, RemoteSlave remoteSlave) {
        logger.warn("[{}][{}] Skipping directory {}: the slave listed it, but it is not in the VFS any more", getPath(),
                remoteSlave.getName(), source.getName());
    }

    private boolean isUnreadable(String name) {
        try {
            getInodeHandleUnchecked(name);
        } catch (UnreadableInodeException e) {
            return true;
        } catch (FileNotFoundException e) {
            // a new one
        }
        return false;
    }

    public void remerge(List<LightRemoteInode> files, RemoteSlave remoteSlave, long lastModified) throws IOException {
        logger.debug("[{}][{}] Handling remerge request", getPath(), remoteSlave.getName());
        long remergeStartedAt = remoteSlave.getRemergeStartedAt();
        Iterator<LightRemoteInode> sourceItr = files.iterator();
        // source comes pre-sorted from the slave
        List<InodeHandle> destinationList = null;
        try {
            destinationList = new ArrayList<>(getInodeHandlesUnchecked());
        } catch (UnreadableInodeException e) {
            // the slave stays online with what the master knew about this directory
            logger.error("[{}][{}] Skipping the listing: the master can't read this directory", getPath(),
                    remoteSlave.getName());
            return;
        } catch (FileNotFoundException e) {
            if (pathMovedAwayDuringRemerge(remergeStartedAt)) {
                // the slave listed it before it was moved or deleted: its files are under the new path now or gone,
                // do not create the old one again
                logger.debug("[{}][{}] Skipping the listing: the directory was moved or deleted after the remerge started",
                        getPath(), remoteSlave.getName());
                return;
            }
            try {
                // create directory for merging
                getParent().createDirectoryRecursive(getName(), true);
            } catch (FileExistsException e1) {
                // Can happen if another slave is remerging the same directory and
                // that thread created the dir between this thread checking and
                // not finding the dir and trying to create it.
            }

            // let's try this again, this time, if it doesn't work, we throw an
            // IOException up the chain
            destinationList = new ArrayList<>(getInodeHandlesUnchecked());
        }
        try {
            // Update the last modified on the dir, this allows us to get a correct
            // timestamp on higher level dirs created recursively when remerging a
            // lower level. Additionally, if the same dir exists on multiple slaves it
            // ensures we use the latest timestamp for the dir from all slaves in the
            // VFS
            compareAndUpdateLastModified(lastModified);
        } catch (FileNotFoundException e) {
            // Not sure if this should be able to happen, for now log an error
            logger.error("Directory not found but was there a second ago!", e);
        }
        destinationList.sort(VirtualFileSystem.INODE_HANDLE_CASE_INSENSITIVE_COMPARATOR);
        Iterator<InodeHandle> destinationItr = destinationList.iterator();
        LightRemoteInode source = null;
        InodeHandle destination = null;
        if (sourceItr.hasNext()) {
            source = sourceItr.next();
        }
        if (destinationItr.hasNext()) {
            destination = destinationItr.next();
        }
        while (true) {
			/*logger.debug("loop, [destination="
					+ (destination == null ? "null" : destination.getName())
					+ "][source="
					+ (source == null ? "null" : source.getName()) + "]");
			*/
            // source & destination are set at the "next to process" one OR are null and at the end of that list

            // case1 : source list is out, remove slave from all remaining files/directories
            if (source == null) {
                logger.debug("[{}][{}] hit case 1 (source == null)", getPath(), remoteSlave.getName());
                while (destination != null) {
                    // can removeSlave()'s from all types of Inodes, no type
                    // checking needed
                    removeSlaveForRemerge(destination, remoteSlave, remergeStartedAt);

                    if (destinationItr.hasNext()) {
                        destination = destinationItr.next();
                    } else {
                        destination = null;
                    }
                }
                // all done, both lists are empty
                return;
            }

            // case2: destination list is out, add files
            if (destination == null) {
                logger.debug("[{}][{}] hit case 2 (destination == null)", getPath(), remoteSlave.getName());

                while (source != null) {
                    if (movedAwayDuringRemerge(source.getName(), remergeStartedAt)) {
                        logger.debug("[{}][{}] Not creating {} again: moved after the remerge started", getPath(),
                                remoteSlave.getName(), source.getName());
                    } else if (isUnreadable(source.getName())) {
                        logger.error("[{}][{}] Skipping {}: the master can't read it", getPath(),
                                remoteSlave.getName(), source.getName());
                    } else if (source.isFile()) {
                        try {
                            createRemergedFile(source, remoteSlave, false);
                        } catch (FileExistsException e) {
                            // File created by another slaves thread since this thread
                            // listed the directory, just need to add this slave to the
                            // list for the file
                            try {
                                getFileUnchecked(source.getName()).addSlave(remoteSlave);
                            } catch (ObjectNotValidException e1) {
                                // File has collided with a dir/link in VFS, create this as a collision
                                if (collisionhandle()) {
                                    collisionHandler(source, remoteSlave);
                                } else {
                                    try {
                                        createRemergedFile(source, remoteSlave, true);
                                    } catch (FileExistsException ignored) {
                                    }
                                    continue;
                                }
                            }
                        }
                    } else {
                        logUnknownDirectory(source, remoteSlave);
                    }
                    if (sourceItr.hasNext()) {
                        source = sourceItr.next();
                    } else {
                        source = null;
                    }
                }
                // all done, both lists are empty
                return;
            }

            // both source and destination are non-null
            // we don't know which one is first alphabetically
            int compare = source.getName().compareToIgnoreCase(destination.getName());
            // compare is < 0, source comes before destination
            // compare is > 0, source comes after destination
            // compare is == 0, they have the same name

            logger.debug("[{}][{}] hit case 3 (source and destination are not null). Compare: {}", getPath(),
                    remoteSlave.getName(), compare);

            if (compare < 0) {
                if (movedAwayDuringRemerge(source.getName(), remergeStartedAt)) {
                    // the listing predates the rename of this name: not a new file, and not a missing directory
                    logger.debug("[{}][{}] Not creating {} again: moved after the remerge started", getPath(),
                            remoteSlave.getName(), source.getName());
                } else if (isUnreadable(source.getName())) {
                    logger.error("[{}][{}] Skipping {}: the master can't read it", getPath(),
                            remoteSlave.getName(), source.getName());
                } else if (source.isFile()) {
                    // add the file
                    try {
                        createRemergedFile(source, remoteSlave, false);
                    } catch (FileExistsException e) {
                        // File created by another slaves thread since this thread
                        // listed the directory, just need to add this slave to the
                        // list for the file
                        try {
                            getFileUnchecked(source.getName()).addSlave(remoteSlave);
                        } catch (ObjectNotValidException e1) {
                            // File has collided with a dir/link in VFS, create this
                            // as a collision
                            if (collisionhandle()) {
                                collisionHandler(source, remoteSlave);
                            } else {
                                createRemergedFile(source, remoteSlave, true);
                            }
                        }
                    }
                } else {
                    logUnknownDirectory(source, remoteSlave);
                }
                // advance one runner
                if (sourceItr.hasNext()) {
                    source = sourceItr.next();
                } else {
                    source = null;
                }
            } else if (compare > 0) {
                // remove the slave
                removeSlaveForRemerge(destination, remoteSlave, remergeStartedAt);
                // advance one runner
                if (destinationItr.hasNext()) {
                    destination = destinationItr.next();
                } else {
                    destination = null;
                }
            } else if (compare == 0) {
                if (destination.isLink()) {
                    // this is bad, links don't exist on slaves
                    // name collision
                    if (source.isFile()) {
                        logger.warn("In remerging {}, a file on the slave ({}" + VirtualFileSystem.separator + "{}) collided with a link on the master", remoteSlave.getName(), getPath(), source.getName());
                        // set crc now?
                        if (collisionhandle()) {
                            collisionHandler(source, remoteSlave);
                        } else {
                            createRemergedFile(source, remoteSlave, true);
                        }
                    } else { // source.isDirectory()
                        // Nothing to worry about
                        // Just log it for your info and move on
                        logger.warn("In remerging {}, a directory on the slave ({}" + VirtualFileSystem.separator + "{}) collided with a link on the master", remoteSlave.getName(), getPath(), source.getName());
                    }
                } else if (source.isFile() && destination.isFile()) {
                    // both files
                    FileHandle destinationFile = (FileHandle) destination;
                    long destinationCRC;
                    try {
                        destinationCRC = destinationFile.getCheckSumCached();
                    } catch (FileNotFoundException e) {
                        destinationCRC = 0L;
                    }

                    if (remoteSlave.remergeChecksums() && destinationCRC == 0L && source.length() != 0L
                            && source.length() == destinationFile.getSize()) {
                        // source file and dest file same size but no crc found in vfs, get crc from slave
                        remoteSlave.putCRCQueue(destinationFile);
                    }

                    if (source.length() != destinationFile.getSize()) {
                        // handle collision
                        Set<RemoteSlave> rslaves = destinationFile.getSlaves();
                        if (rslaves.contains(remoteSlave)
                                && keepSlaveDuringRemerge(destinationFile, remoteSlave, remergeStartedAt)) {
                            // the slave listed its copy before it changed (an upload to it still running, or done
                            // after the remerge started): the other size is not a collision and not the file's
                            // size, leave the file alone, even when this is its only slave (the upload sets the
                            // size). A file the master does not have on this slave is a real collision, handled below
                        } else if (rslaves.contains(remoteSlave) && rslaves.size() == 1) {
                            // size of the file has changed, but since this is the only slave with the file, just change the size
                            destinationFile.setSize(source.length());
                        } else {
                            if (rslaves.contains(remoteSlave)) {
                                // the master thought the slave had the file, it's not the same size anymore, remove it
                                destinationFile.removeSlave(remoteSlave);
                            }
                            logger.warn("In remerging {}, a file on the slave ({}" + VirtualFileSystem.separator + "{}) collided with a file on the master", remoteSlave.getName(), getPath(), source.getName());
                            if (collisionhandle()) {
                                collisionHandler(source, remoteSlave);
                            } else {
                                createRemergedFile(source, remoteSlave, true);
                            }
                        }
                    } else {
                        destinationFile.addSlave(remoteSlave);
                    }
                } else if (source.isDirectory() && destination.isDirectory()) {
                    // this is good, do nothing other than take up this case
                } else {
                    // we have a directory/name collision, let's find which one
                    // :)
                    if (source.isDirectory()) { // & destination.isFile()
                        // we don't care about directories on the slaves, let's
                        // just skip it
                        logger.warn("In remerging {}, a directory on the slave ({}" + VirtualFileSystem.separator + "{}) collided with a file on the master", remoteSlave.getName(), getPath(), source.getName());
                    } else {
                        // source.isFile() && destination.isDirectory()
                        // handle collision
                        if (collisionhandle()) {
                            collisionHandler(source, remoteSlave);
                        } else {
                            createRemergedFile(source, remoteSlave, true);
                        }
                        // set crc now?
                    }
                }
                // advance both runners, they were equal
                if (destinationItr.hasNext()) {
                    destination = destinationItr.next();
                } else {
                    destination = null;
                }
                if (sourceItr.hasNext()) {
                    source = sourceItr.next();
                } else {
                    source = null;
                }
            }
        }
    }

    /**
     * Shortcut to create "owner-less" directories.
     *
     * @param name
     * @return the created directory
     * @throws FileExistsException
     * @throws FileNotFoundException
     */
    public DirectoryHandle createDirectorySystem(String name) throws FileExistsException, FileNotFoundException {
        return createDirectorySystem(name, false);
    }

    /**
     * Shortcut to create "owner-less" directories.
     *
     * @param name
     * @param placeHolderLastModified
     * @return the created directory
     * @throws FileExistsException
     * @throws FileNotFoundException
     */
    protected DirectoryHandle createDirectorySystem(String name, boolean placeHolderLastModified)
            throws FileExistsException, FileNotFoundException {
        return createDirectoryUnchecked(name, "drftpd", "drftpd", placeHolderLastModified);
    }

    /**
     * Given a DirectoryHandle, it makes sure that this directory and all of its parent(s) exist
     *
     * @param name
     * @throws FileExistsException
     * @throws FileNotFoundException
     */
    public void createDirectoryRecursive(String name)
            throws FileExistsException, FileNotFoundException {
        createDirectoryRecursive(name, false);
    }

    /**
     * Given a DirectoryHandle, it makes sure that this directory and all of its parent(s) exist
     *
     * @param name
     * @param placeHolderLastModified
     * @throws FileExistsException
     * @throws FileNotFoundException
     */
    public void createDirectoryRecursive(String name, boolean placeHolderLastModified)
            throws FileExistsException, FileNotFoundException {
        DirectoryHandle dir = null;
        try {
            dir = createDirectorySystem(name, placeHolderLastModified);
        } catch (FileNotFoundException e) {
            getParent().createDirectoryRecursive(getName(), placeHolderLastModified);
        } catch (FileExistsException e) {
            throw new FileExistsException("Object already exists -- "
                    + getPath() + name);
        }
        if (dir == null) {
            dir = createDirectorySystem(name, placeHolderLastModified);
        }
        logger.debug("Created directory {}", dir);
    }

    /**
     * Creates a Directory object in the FileSystem with this directory as its parent.<br>
     * This method does not check for permissions, so be careful while using it.<br>
     *
     * @param name
     * @param user
     * @param group
     * @return the created directory.
     * @throws FileNotFoundException
     * @throws FileExistsException
     */
    public DirectoryHandle createDirectoryUnchecked(String name, String user,
                                                    String group) throws FileExistsException, FileNotFoundException {
        return createDirectoryUnchecked(name, user, group, false);
    }

    /**
     * Creates a Directory object in the FileSystem with this directory as its parent.<br>
     * This method does not check for permissions, so be careful while using it.<br>
     *
     * @param name
     * @param user
     * @param group
     * @param placeHolderLastModified
     * @return the created directory.
     * @throws FileNotFoundException
     * @throws FileExistsException
     */
    protected DirectoryHandle createDirectoryUnchecked(String name, String user,
                                                       String group, boolean placeHolderLastModified) throws FileExistsException, FileNotFoundException {
        getInode().createDirectory(name, user, group, placeHolderLastModified);
        try {
            return getDirectoryUnchecked(name);
        } catch (FileNotFoundException | ObjectNotValidException e) {
            throw new RuntimeException("Something really funky happened, we just created it", e);
        }
    }

    /**
     * Attempts to create a Directory in the FileSystem with this directory as parent.
     *
     * @param user
     * @param name
     * @return the created directory.
     * @throws PermissionDeniedException if the given user is not allowed to create dirs.
     * @throws FileExistsException
     * @throws FileNotFoundException
     */
    public DirectoryHandle createDirectory(User user, String name)
            throws PermissionDeniedException, FileExistsException, FileNotFoundException {
        if (user == null) {
            throw new PermissionDeniedException("User cannot be null");
        }

        DirectoryHandle newDir = getNonExistentDirectoryHandle(name);

        checkHiddenPath(newDir, user);

        PermissionDecision decision = getVFSPermissions().checkPathPermissionDecision("makedir", user, newDir);
        if (!decision.allowed()) {
            throw new PathPermissionDeniedException("You are not allowed to create a directory at " + newDir.getParent(), decision);
        }

        return createDirectoryUnchecked(name, user.getName(), user.getGroup().getName());
    }

    /**
     * Creates a File object in the FileSystem with this directory as its parent.<br>
     * This method does not check for permissions, so be careful while using it.<br>
     *
     * @param name
     * @param user
     * @param group
     * @param initialSlave
     * @return the created file.
     * @throws FileExistsException
     * @throws FileNotFoundException
     */
    public FileHandle createFileUnchecked(String name, String user, String group,
                                          RemoteSlave initialSlave) throws FileExistsException,
            FileNotFoundException {
        return createFileUnchecked(name, user, group, initialSlave, 0L, false, 0L);
    }

    /**
     * Creates a File object in the FileSystem with this directory as its parent.<br>
     * This method does not check for permissions, so be careful while using it.<br>
     *
     * @param name
     * @param user
     * @param group
     * @param initialSlave
     * @param lastModified
     * @param setLastModified
     * @param size
     * @return the created file.
     * @throws FileExistsException
     * @throws FileNotFoundException
     */
    protected FileHandle createFileUnchecked(String name, String user, String group,
                                             RemoteSlave initialSlave, long lastModified, boolean setLastModified, long size) throws FileExistsException,
            FileNotFoundException {
        getInode().createFile(name, user, group, initialSlave.getName(), lastModified, setLastModified, size);
        try {
            return getFileUnchecked(name);
        } catch (FileNotFoundException | ObjectNotValidException e) {
            throw new RuntimeException("Something really funky happened, we just created it", e);
        }
    }

    /**
     * Attempts to create a File in the FileSystem having this directory as parent.
     *
     * @param user
     * @param name
     * @param initialSlave
     * @return
     * @throws PermissionDeniedException if the user is not allowed to create a file in this dir.
     * @throws FileExistsException
     * @throws FileNotFoundException
     */
    public FileHandle createFile(User user, String name, RemoteSlave initialSlave)
            throws PermissionDeniedException, FileExistsException, FileNotFoundException {
        if (user == null) {
            throw new PermissionDeniedException("User cannot be null");
        }

        checkHiddenPath(this, user);

        PermissionDecision decision = getVFSPermissions().checkPathPermissionDecision("upload", user, getNonExistentFileHandle(name));
        if (!decision.allowed()) {
            throw new PathPermissionDeniedException("You are not allowed to upload to " + getPath(), decision);
        }

        return createFileUnchecked(name, user.getName(), user.getGroup().getName(), initialSlave);
    }

    /**
     * Creates a Link object in the FileSystem with this directory as its parent
     */
    public LinkHandle createLinkUnchecked(String name, String target, String user,
                                          String group) throws FileExistsException, FileNotFoundException {
        getInode().createLink(name, target, user, group);
        try {
            return getLinkUnchecked(name);
        } catch (FileNotFoundException | ObjectNotValidException e) {
            throw new RuntimeException("Something really funky happened, we just created it", e);
        }
    }

    public LinkHandle createLink(User user, String name, String target)
            throws FileExistsException, FileNotFoundException, PermissionDeniedException {
        if (user == null) {
            throw new PermissionDeniedException("User cannot be null");
        }

        // check if this dir is hidden.
        checkHiddenPath(this, user);

        InodeHandle inode = getInodeHandle(target, user);

        // check if the target is hidden
        checkHiddenPath(inode, user);

        if (inode.isLink()) {
            throw new PermissionDeniedException("Impossible to point a link to a link");
        }

        return createLinkUnchecked(name, target, user.getName(), user.getGroup().getName());
    }

    public boolean isRoot() {
        return equals(GlobalContext.getGlobalContext().getRoot());
    }

    /**
     * Returns a FileHandle for a path given by a user, relative to this directory, that may not exist yet
     * (PRET, STOR, permission checks before a transfer).
     * <p>
     * The path is the one the VFS really uses for that argument: the VFS resolves "." and "..", looks names up
     * without case and follows links inside a path, so "/pub/../vip/file", "/VIP/file" or a path through a link
     * all reach /vip/file. Permission checks (perms.conf globs, matched with case) must see that real path, not
     * the spelling, or they can be bypassed. When the parent directory exists the result is its real path plus
     * the last name (the stored name when that entry exists, the link target for a link); otherwise the
     * argument is only normalized.
     */
    public FileHandle getNonExistentFileHandle(String argument) {
        String path = argument.startsWith(VirtualFileSystem.separator) ? argument
                : (isRoot() ? "" : getPath()) + VirtualFileSystem.separator + argument;
        return new FileHandle(realPath(path));
    }

    /**
     * The path the VFS reaches for an absolute path, see {@link #getNonExistentFileHandle(String)}.
     */
    static String realPath(String path) {
        VirtualFileSystem vfs = VirtualFileSystem.getVirtualFileSystem();
        try {
            return followLinks(vfs, vfs.getInodeByPath(path)).getPath();
        } catch (FileNotFoundException | RuntimeException e) {
            // does not exist (yet): the parent may
        }
        String normalized = normalize(path);
        int last = normalized.lastIndexOf(VirtualFileSystem.separator);
        if (last < 0 || normalized.equals(VirtualFileSystem.separator)) {
            return normalized;
        }
        String parent = last == 0 ? VirtualFileSystem.separator : normalized.substring(0, last);
        String name = normalized.substring(last + 1);
        // the parent as the VFS reaches it from the spelled path, which can differ from the normalized one
        String spelledParent = path.lastIndexOf(VirtualFileSystem.separator) <= 0 ? VirtualFileSystem.separator
                : path.substring(0, path.lastIndexOf(VirtualFileSystem.separator));
        for (String candidate : new String[]{spelledParent, parent}) {
            try {
                VirtualFileSystemInode dir = followLinks(vfs, vfs.getInodeByPath(candidate));
                if (dir.isDirectory()) {
                    String dirPath = dir.getPath();
                    return (dirPath.equals(VirtualFileSystem.separator) ? "" : dirPath) + VirtualFileSystem.separator + name;
                }
            } catch (FileNotFoundException | RuntimeException e) {
                // try the next one
            }
        }
        return normalized;
    }

    private static VirtualFileSystemInode followLinks(VirtualFileSystem vfs, VirtualFileSystemInode inode)
            throws FileNotFoundException {
        // a few levels, links to links are rare and a loop must not hang the command
        for (int i = 0; i < 8 && inode.isLink(); i++) {
            String target = ((VirtualFileSystemLink) inode).getLinkPath();
            if (!target.startsWith(VirtualFileSystem.separator)) {
                String parent = inode.getParent().getPath();
                target = (parent.equals(VirtualFileSystem.separator) ? "" : parent) + VirtualFileSystem.separator + target;
            }
            inode = vfs.getInodeByPath(target);
        }
        if (inode.isLink()) {
            throw new FileNotFoundException("Too many levels of links");
        }
        return inode;
    }

    /**
     * Lexical clean up of an absolute path: "//", "." and ".." ("/.." stays "/").
     */
    static String normalize(String path) {
        Deque<String> parts = new ArrayDeque<>();
        for (String part : path.split(VirtualFileSystem.separator)) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (part.equals("..")) {
                parts.pollLast();
            } else {
                parts.addLast(part);
            }
        }
        return VirtualFileSystem.separator + String.join(VirtualFileSystem.separator, parts);
    }

    public void removeSlave(RemoteSlave rslave) throws FileNotFoundException {
        if (getInode().getRefCountForSlave(rslave.getName()) == 0) {
            return;
        }
        boolean empty = isEmptyUnchecked();
        for (InodeHandle inode : getInodeHandlesUnchecked()) {
            inode.removeSlave(rslave);
        }
        if (!empty && isEmptyUnchecked()) { // if it wasn't empty before, but is now, delete it
            deleteUnchecked();
        }
    }

    public boolean isEmptyUnchecked() throws FileNotFoundException {
        return getInodeHandlesUnchecked().size() == 0;
    }

    public boolean isEmpty(User user) throws FileNotFoundException, PermissionDeniedException {
        // let's fetch the list of existent files inside this dir
        // if the dir does not exist, FileNotFoundException is thrown
        // if the dir exists the operation continues smoothly.
        getInode();

        try {
            checkHiddenPath(this, user);
        } catch (FileNotFoundException e) {
            // either a race condition happened or the dir is hidden
            // cuz we just checked and the dir was here.
            throw new PermissionDeniedException("Unable to check if the directory is empty.");
        }

        return isEmptyUnchecked();
    }

    @Override
    public boolean isDirectory() {
        return true;
    }

    @Override
    public boolean isFile() {
        return false;
    }

    @Override
    public boolean isLink() {
        return false;
    }

    @Override
    public void deleteUnchecked() throws FileNotFoundException {
        abortAllTransfers("Directory " + getPath() + " is being deleted");
        getInode().recordDeleted();
        GlobalContext.getGlobalContext().getSlaveManager().deleteOnAllSlaves(this);
        super.deleteUnchecked();
    }

    public long validateSizeRecursive() throws FileNotFoundException {
        Set<InodeHandle> inodes = getInodeHandlesUnchecked();
        long newSize = 0;
        long oldSize = getSize();
        for (InodeHandle inode : inodes) {
            if (inode.isDirectory()) {
                ((DirectoryHandle) inode).validateSizeRecursive();
            }
            newSize += inode.getSize();
        }
        // Adjust by the difference so the parents up to / are corrected too: setSize() only changes
        // this directory. The fixes of the subdirectories above already reached this directory
        // through addSize(), so take the difference against the size it has now, not oldSize.
        VirtualFileSystemDirectory dir = getInode();
        synchronized (dir) {
            dir.addSize(newSize - dir.getSize());
        }
        return oldSize - newSize;
    }

    protected void compareAndUpdateLastModified(long lastModified) throws FileNotFoundException {
        getInode().compareAndUpdateLastModified(lastModified);
    }

    public void recalcSlaveRefCounts() throws FileNotFoundException {
        getInode().recalcSlaveRefCounts();
    }
}
