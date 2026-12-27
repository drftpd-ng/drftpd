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

import com.cedarsoftware.util.io.JsonIoException;
import com.cedarsoftware.util.io.JsonReader;
import com.cedarsoftware.util.io.JsonWriter;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.io.PermissionDeniedException;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.exceptions.FatalException;
import org.drftpd.master.io.SafeFileOutputStream;
import org.drftpd.master.vfs.event.*;

import java.io.*;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public class VirtualFileSystem {

    public static final String dirName = ".dirProperties";
    public static final String fileSystemPath = "userdata/vfs";
    public static final String separator = "/";
    protected static final InodeHandleCaseInsensitiveComparator INODE_HANDLE_CASE_INSENSITIVE_COMPARATOR =
            new InodeHandleCaseInsensitiveComparator();
    private static final Logger logger = LogManager.getLogger(VirtualFileSystem.class);
    private static final DirInodeFilenameFilter dirFilter = new DirInodeFilenameFilter();
    private static VirtualFileSystem _vfs = null;
    // Orders json writes against deletes, see deleteInode()
    private final Object _diskLock = new Object();
    private VirtualFileSystemRoot _root = null;

    /**
     * Create a VirtualFileSystem object, creating or not a new directory tree.
     * If there's a pre-existing tree, it loads the data, if not, it creates a
     * new one.<br>
     *
     * <br>
     * This constructor is private due to the Singleton architecture.
     */
    private VirtualFileSystem() {
        new File(fileSystemPath).mkdirs();
        try {
            _root = (VirtualFileSystemRoot) loadInode(separator);
        } catch (FileNotFoundException e) {
            createRootDirectory();
        }
    }

    /**
     * Takes /path/dir/name and returns name
     */
    public static String getLast(String path) {
        String toReturn = path.substring(path.lastIndexOf(separator) + 1);
        if (toReturn.equals("")) {
            return separator;
        }
        return toReturn;
    }

    /**
     * Singleton method.
     *
     * @return a VirtualFileSystem object, core of the FS.
     */
    public static VirtualFileSystem getVirtualFileSystem() {
        if (_vfs == null) {
            _vfs = new VirtualFileSystem();
            _vfs._root.commit();
        }
        return _vfs;
    }

    /**
     * Takes /path/dir/name and returns /path/dir
     */
    public static String stripLast(String path) {
        // logger.debug("stripLast(" + path + ")");
        if (!(path.startsWith(VirtualFileSystem.separator))) {
            throw new IllegalArgumentException(
                    "stripLast() needs to be supplied with a full path, i.e, start with \"/\"");
        }
        String toReturn = path.substring(0, path.lastIndexOf(separator));
        if (toReturn.equals("")) {
            return "/";
        }
        return toReturn;
    }

    /**
     * Accepts a path and makes sure it doesn't end with /, (except for Root)
     * Example: Given "directory/subdir/file/" returns "directory/subdir/file"
     *
     * @param path
     * @return
     */
    public static String fixPath(String path) {
        if (path.equals(VirtualFileSystem.separator)) {
            return VirtualFileSystem.separator;
        }
        if (path.endsWith(VirtualFileSystem.separator)) {
            return path.substring(0, path.length() - 1);
        }
        return path;
    }

    private VirtualFileSystemRoot createRootDirectory()
        throws FatalException {
        logger.info("Creating new root filesystem");
        logger.info("If you have already created your filesystem, then stop removing or corrupting your "
                + dirName + " file!");

        File rootPath = new File(fileSystemPath);
        Boolean created = rootPath.mkdirs();
        if (!created && !rootPath.exists()) {
            logger.fatal("Error creating root filesystem: " + fileSystemPath);
            throw new FatalException("Error creating root filesystem: " + fileSystemPath);
        }

        _root = new VirtualFileSystemRoot("drftpd", "drftpd");
        File rootFile = new File(fileSystemPath);
        String[] fileList = rootFile.list(dirFilter);
        if (fileList == null) {
            logger.fatal("Error getting rootDirectory file list for: " + fileSystemPath);
            throw new FatalException("Error getting rootDirectory file list for: " + fileSystemPath);
        }

        _root.setFiles(fileList);
        _root.commit();
        _root.inodeLoadCompleted();
        return _root;
    }

    /**
     * Deletes a directory or a file from the dir tree, deleting data from the
     * disk also.<br>
     * The inode is marked as deleted first, under the lock taken by {@link #writeInode(VirtualFileSystemInode)}:
     * the json files of its children (for a directory) can still be queued in the {@link CommitManager}, or be
     * committed later by a transfer or a plugin that still holds them, and writing them would re-create the
     * deleted directory on disk, which then comes back after a restart.
     *
     * @param inode the inode to delete
     */
    protected void deleteInode(VirtualFileSystemInode inode) {
        synchronized (_diskLock) {
            // A write in progress ends before this, the later ones see the mark: no need to hold the lock
            // while the tree is removed
            inode.markDeleted();
        }
        if (!recursiveDelete(new File(getRealPath(inode.getPath())))) {
            logger.error("Some VFS entries of {} could not be removed from {} (see the warnings above), the remaining"
                    + " ones come back after a restart until they are removed", inode.getPath(), fileSystemPath);
        }
    }

    /**
     * Accepts a String path that starts with "/" and walks through the
     * structure to get it.
     *
     * @param path
     * @return the requested Inode, if it exists.
     * @throws FileNotFoundException if the inode doesnt exist.
     */
    protected VirtualFileSystemInode getInodeByPath(String path)
            throws FileNotFoundException {
        if (path.startsWith("//")) {
            path = path.substring(1);
            // this is a hack, i haven't figured out the problem yet
        }
        if (path.equals(separator)) {
            return _root;
        }
        path = path.substring(1);
        VirtualFileSystemDirectory walker = _root;
        VirtualFileSystemInode inode = null;
        String[] values = path.split(separator);
        for (int x = 0; x < values.length; x++) {
            inode = walker.getInodeByName(values[x]);
            if (inode.isDirectory()) {
                walker = (VirtualFileSystemDirectory) inode;
            } else if (inode.isLink() && (x != values.length - 1)) {
                walker = (VirtualFileSystemDirectory) getInodeByPath(((VirtualFileSystemLink) inode).getLinkPath());
            } else { // We better be at the end of the array
                if (x != values.length - 1) {
                    // Can't get /path/name/file when /path/name is a File
                    throw new FileNotFoundException("Inode does not exist");
                }
            }
        }
        // logger.debug("getInodeByPath(/" + path + ")--returning--" + inode);
        return inode;
    }

    /**
     * @param path
     * @return the real path of the file on the disk.<br>
     * Ex: getRealPath('PICS/me.jpg') would return 'files/PICS/me.jpg'
     */
    private String getRealPath(String path) {
        return fileSystemPath + path;
    }

    /**
     * @return the root directory.
     */
    protected VirtualFileSystemRoot getRoot() {
        return _root;
    }

    /**
     * Accepts a String path that starts with "/" and unserializes the requested
     * Inode.<br>
     * A file that is there but can't be read now (for example "Too many open files" or a disk error) is left alone,
     * the next call tries again. Only a file that was read and is not valid is replaced (a directory) or removed.
     *
     * @throws UnreadableInodeException if the inode can't be read now.
     * @throws FileNotFoundException if the inode doesn't exist.
     */
    protected VirtualFileSystemInode loadInode(String path)
            throws FileNotFoundException {
        String fullPath = fileSystemPath + path;
        logger.debug("Loading inode - {}", fullPath);
        File jsonFile = new File(fullPath);
        File realDirectory = null;
        if (jsonFile.isDirectory()) {
            realDirectory = jsonFile;
            fullPath = fullPath + separator + dirName;
            jsonFile = new File(fullPath);
        }
        byte[] json = null;
        String[] fileList = null;
        try {
            if (realDirectory != null) {
                fileList = listFiles(realDirectory);
            }
            json = readFile(jsonFile);
        } catch (IOException e) {
            logger.error("Unable to read {}, it is left as it is", fullPath, e);
            if (getLast(path).equals(separator)) {
                throw new FatalException("Unable to read the root of the filesystem: " + fullPath, e);
            }
            throw new UnreadableInodeException(path, e);
        }
        try {
            if (json == null) {
                throw new FileNotFoundException(fullPath);
            }
            VirtualFileSystemInode inode = parseInode(json);
            inode.setName(getLast(path));
            if (inode.isDirectory()) {
                VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) inode;
                dir.setFiles(fileList);
            }
            inode.inodeLoadCompleted();
            return inode;
        } catch (Exception e) {
            boolean corruptedJsonFile = json != null;
            if (corruptedJsonFile) {
                // parsing error! Let's get rid of the offending bugger
                jsonFile.delete();
            }
            // if this object is the Root object, let's create it and get outta
            // here
            if (getLast(path).equals(separator)) {
                return createRootDirectory();
            }

            VirtualFileSystemDirectory parentInode;
            {
                VirtualFileSystemInode inode = getInodeByPath(stripLast(path));
                if (inode.isDirectory()) {
                    parentInode = (VirtualFileSystemDirectory) inode;
                } else {
                    // the parent is a Directory on the REAL filesystem and
                    // a something else on our virtual one...
                    throw new FileNotFoundException("You're filesystem is really messed up");
                }
            }
            if (realDirectory != null && realDirectory.exists()) {
                // let's create the .dirProperties file from what we know since
                // it should be there
                VirtualFileSystemDirectory directory = parentInode.createDirectoryRaw(getLast(path), "drftpd", "drftpd");
                if (fileList != null) {
                    // what is in the directory is still there
                    directory.setFiles(fileList);
                }
                return parentInode.getInodeByName(getLast(path));
            }
            if (corruptedJsonFile) {
                // we already deleted the file, but we need to tell the parent
                // directory that it doesn't exist anymore
                logger.debug("Error loading {}, deleting file", fullPath, e);
                parentInode.removeMissingChild(getLast(path));
            }
            throw new FileNotFoundException();
        }
    }

    private static VirtualFileSystemInode parseInode(byte[] json) throws IOException {
        try (JsonReader reader = new JsonReader(new ByteArrayInputStream(json))) {
            return (VirtualFileSystemInode) reader.readObject();
        }
    }

    /**
     * @return the content of the file, or null if there is no such file
     * @throws IOException if the file is there but can't be read
     */
    private static byte[] readFile(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            return in.readAllBytes();
        } catch (FileNotFoundException e) {
            // also thrown when the file can't be opened, for example with too many open files
            if (file.exists()) {
                throw e;
            }
            return null;
        }
    }

    /**
     * @return the names in a directory of the VFS on the disk, or null if there is no such directory
     * @throws IOException if the directory is there but can't be read
     */
    private static String[] listFiles(File directory) throws IOException {
        String[] files = directory.list(dirFilter);
        if (files == null && directory.exists()) {
            throw new IOException("Unable to list " + directory);
        }
        return files;
    }

    /**
     * If 'file' is a directory, it recurses through it and deletes, everything
     * inside it.<br>
     * If 'file' is an actual file, it simply deletes it.<br>
     * An entry that cannot be listed or deleted is logged with its path and the walk goes on with the
     * others: stopping halfway (a directory whose listing failed used to throw a NullPointerException)
     * left more of the tree on disk. A failed delete is tried once more, as a file can be held briefly
     * (for instance by a virus scanner on Windows).
     *
     * @param file
     * @return true if 'file' and everything inside it are gone (or were not there)
     */
    static boolean recursiveDelete(File file) {
        if (file.isDirectory()) {
            File[] files = file.listFiles();
            if (files == null) {
                logger.warn("Could not list local entry {}, deleting what can be deleted", file.getAbsolutePath());
            } else {
                for (File file1 : files) {
                    recursiveDelete(file1);
                }
            }
        }
        if (file.exists() && !file.delete() && file.exists() && !file.delete()) {
            logger.warn("Could not delete local entry {}, check permissions", file.getAbsolutePath());
        }
        // A directory with something left inside cannot be deleted, so this covers the whole tree
        return !file.exists();
    }

    /**
     * Rename the file/directory.
     *
     * @param source
     * @param destination
     * @throws FileNotFoundException     if there's no such file/dir.
     * @throws PermissionDeniedException if there's no permission to rename.
     */
    protected void renameInode(String source, String destination)
            throws FileNotFoundException, PermissionDeniedException {
        File file = new File(getRealPath(source));
        if (!file.exists()) {
            throw new FileNotFoundException(source + " cannot be found");
        }
        boolean result = file.renameTo(new File(getRealPath(destination)));
        if (!result) {
            throw new PermissionDeniedException("Cannot rename " + source
                    + " to " + destination);
        }
    }

    /**
     * Write the Inode data to the disk.
     *
     * @param inode
     */
    protected void writeInode(VirtualFileSystemInode inode) {
        synchronized (_diskLock) {
            if (inode.isDeleted()) {
                logger.debug("Not writing {}, it or a directory above it has been deleted", inode.getPath());
                return;
            }
            writeInodeUnlocked(inode);
        }
    }

    private void writeInodeUnlocked(VirtualFileSystemInode inode) {
        String fullPath = getRealPath(inode.getPath());
        if (inode instanceof VirtualFileSystemRoot) {
            new File(fileSystemPath).mkdirs();
            fullPath = fullPath + separator + dirName;
        } else if (inode.isDirectory()) {
            new File(fullPath).mkdirs();
            fullPath = fullPath + separator + dirName;
        } else {
            new File(getRealPath(inode.getParent().getPath())).mkdirs();
        }
        Map<String, Object> params = new HashMap<>();
        params.put(JsonWriter.PRETTY_PRINT, true);
        try (OutputStream out = new SafeFileOutputStream(fullPath);
             JsonWriter writer = new JsonWriter(out, params)) {
            writer.write(inode);
            logger.debug("Wrote fullPath {}", fullPath);
        } catch (IOException | JsonIoException e) {
            logger.error("Unable to write {} to disk", fullPath, e);
        }
    }

    protected void notifyOwnershipChanged(VirtualFileSystemInode inode, String owner, String group) {
        logger.debug("Notifying that ownership of {} has changed to: {}/{}", inode.getPath(), owner, group);

        publishAsyncEvent(new VirtualFileSystemOwnershipEvent(inode, inode.getPath(), owner, group));
    }

    protected void notifySlavesChanged(VirtualFileSystemFile inode, Set<String> slaves) {
        logger.debug("Notifying the list of slaves of {} has changed to: {}", inode.getPath(), slaves);

        publishAsyncEvent(new VirtualFileSystemSlaveEvent(inode, inode.getPath(), slaves));
    }

    protected void notifyInodeRenamed(String sourcePath, VirtualFileSystemInode destination) {
        logger.debug("Notifying that {} has been renamed to {}", sourcePath, destination.getPath());

        publishAsyncEvent(new VirtualFileSystemRenameEvent(sourcePath, destination, destination.getPath()));
    }

    protected void notifyInodeCreated(VirtualFileSystemInode inode) {
        logger.debug("Notifying that {} has been created", inode.getPath());

        publishAsyncEvent(new VirtualFileSystemInodeCreatedEvent(inode, inode.getPath()));
    }

    protected void notifyInodeDeleted(VirtualFileSystemInode inode, String path) {
        logger.debug("Notifying that {} has been deleted", path);

        publishAsyncEvent(new VirtualFileSystemInodeDeletedEvent(inode, path));
    }

    protected void notifySizeChanged(VirtualFileSystemInode inode, long size) {
        logger.debug("Notifying that the size of {} has changed to: {}", inode.getPath(), size);

        publishAsyncEvent(new VirtualFileSystemSizeEvent(inode, inode.getPath(), size));
    }

    protected void notifyLastModifiedChanged(VirtualFileSystemInode inode, long lastmodified) {
        logger.debug("Notifying that the last modified timestamp of {} has changed to: {}", inode.getPath(), lastmodified);

        publishAsyncEvent(new VirtualFileSystemLastModifiedEvent(inode, inode.getPath(), lastmodified));
    }

    protected void notifyInodeRefresh(VirtualFileSystemInode inode, boolean sync) {
        logger.debug("Notifying that a refresh has been requested for {}", inode.getPath());

        if (sync) {
            publishSyncEvent(new VirtualFileSystemInodeRefreshEvent(inode, inode.getPath()));
        } else {
            publishAsyncEvent(new VirtualFileSystemInodeRefreshEvent(inode, inode.getPath()));
        }
    }

    private void publishAsyncEvent(VirtualFileSystemEvent event) {
        GlobalContext.getEventService().publishAsync(event);
    }

    private void publishSyncEvent(VirtualFileSystemEvent event) {
        GlobalContext.getEventService().publish(event);
    }

    static class InodeHandleCaseInsensitiveComparator implements Comparator<InodeHandle> {

        public int compare(InodeHandle inode0, InodeHandle inode1) {
            return String.CASE_INSENSITIVE_ORDER.compare(inode0.getName(), inode1.getName());
        }
    }

    static class DirInodeFilenameFilter implements FilenameFilter {

        @Override
        public boolean accept(File dir, String file) {
            return !file.equals(dirName);
        }

    }
}
