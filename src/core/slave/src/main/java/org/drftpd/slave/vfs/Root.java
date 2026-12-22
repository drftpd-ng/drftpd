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
package org.drftpd.slave.vfs;

import org.drftpd.common.io.PhysicalFile;

import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.LogManager;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * @author mog
 * @version $Id$
 */
public class Root {
    private static final Logger logger = LogManager.getLogger(Root.class);

    private static final String separator = "/";
    private final PhysicalFile _rootFile;
    private long _lastModified;

    public Root(String root) throws IOException {
        _rootFile = new PhysicalFile(new PhysicalFile(root).getCanonicalFile());
        _lastModified = getFile().lastModified();
    }

    public PhysicalFile getFile() {
        return _rootFile;
    }

    public String getPath() {
        return _rootFile.getPath();
    }

    public long lastModified() {
        return _lastModified;
    }

    public void touch() {
        getFile().setLastModified(_lastModified = System.currentTimeMillis());
    }

    public String toString() {
        return "[root=" + getPath() + "]";
    }

    public long getDiskSpaceAvailable() {
        return getFile().getUsableSpace();
    }

    public long getDiskSpaceCapacity() {
        return getFile().getTotalSpace();
    }

    public PhysicalFile getFile(String path) {
        return new PhysicalFile(getPath() + separator + path);
    }

    /* (non-Javadoc)
     * @see java.lang.Object#equals(java.lang.Object)
     */
    //@Override
    public boolean equals(Object arg0) {
        if (!(arg0 instanceof Root)) {
            return false;
        }
        Root r = (Root) arg0;
        return r.getPath().equals(getPath());
    }

    /**
     * Adds every directory of this root below {@code basePath} ("/" for all, otherwise a master path such as
     * "/a/b"), with its content, to the tree, keyed by its path relative to the root ("" for the root itself). Nothing
     * is added when this root does not have basePath. A directory found in several roots is merged; for a file found
     * in several roots the copy of the first root walked is kept. An entry that cannot be read is reported to
     * {@code problems} and left out (a directory that cannot be opened is listed empty); the walk goes on with the
     * rest.
     */
    public void getAllInodes(String basePath, Map<String, DirectoryContent> inodeTree, BooleanSupplier cancelled,
                             Consumer<String> problems) throws IOException {
        if (inodeTree == null) {
            throw new IllegalArgumentException("inodeTree is null");
        }
        new FileTreeWalker(inodeTree, cancelled, problems).walk(getPath(), basePath);
    }

    /** The key {@link #getAllInodes} uses for a master path: "" for "/", otherwise "/a/b" with the local separator. */
    public static String treeKey(String masterPath) {
        String relative = masterPath.replaceAll("^/+|/+$", "");
        return relative.isEmpty() ? "" : File.separator + relative.replace("/", File.separator);
    }

    /** A directory found on disk: its own attributes and its entries by name. */
    public static final class DirectoryContent {
        public BasicFileAttributes dirAttributes;
        public final Map<String, BasicFileAttributes> inodes = new TreeMap<>();

        public DirectoryContent(BasicFileAttributes dirAttributes) {
            this.dirAttributes = dirAttributes;
        }
    }

    private static final class FileTreeWalker extends SimpleFileVisitor<Path> {
        private final Map<String, DirectoryContent> _inodeTree;
        private final BooleanSupplier _cancelled;
        private final Consumer<String> _problems;
        private Path _rootPath;
        private Path _startPath;

        private FileTreeWalker(Map<String, DirectoryContent> inodeTree, BooleanSupplier cancelled,
                               Consumer<String> problems) {
            _inodeTree = inodeTree;
            _cancelled = cancelled;
            _problems = problems;
        }

        private void walk(String root, String basePath) throws IOException {
            _rootPath = Paths.get(root).toRealPath();
            String relative = treeKey(basePath);
            _startPath = relative.isEmpty() ? _rootPath : _rootPath.resolve(relative.substring(1)).normalize();
            if (!_startPath.startsWith(_rootPath)) {
                throw new IllegalArgumentException(String.format("Path %s is not part of root %s", basePath, _rootPath));
            }
            if (!Files.isDirectory(_startPath, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            Files.walkFileTree(_startPath, this);
        }

        /** "" for the root, otherwise the path below the root with a leading separator */
        private String rootRelativePath(Path path) {
            Path normalizedPath = path.normalize();
            if (!normalizedPath.startsWith(_rootPath)) {
                throw new IllegalArgumentException(String.format("Path %s is not part of root %s", path, _rootPath));
            }
            String relative = _rootPath.relativize(normalizedPath).toString();
            return relative.isEmpty() ? "" : File.separator + relative;
        }

        /**
         * Records a directory and lists it in its parent. Files.walkFileTree() visits a directory before what is in
         * it, so the parent is already known.
         */
        private void addDir(Path dir, BasicFileAttributes attrs) {
            String path = rootRelativePath(dir);
            DirectoryContent content = _inodeTree.get(path);
            if (content == null) {
                _inodeTree.put(path, new DirectoryContent(attrs));
            } else if (attrs.lastModifiedTime().compareTo(content.dirAttributes.lastModifiedTime()) > 0) {
                // keep the newest time of a directory found in several roots
                content.dirAttributes = attrs;
            }
            if (!dir.equals(_startPath)) {
                // the master expects subdirectories in the listing of their parent
                addEntry(dir, attrs);
            }
        }

        /**
         * The attributes of a directory read from the directory itself. On Windows walkFileTree() gives those stored in
         * the listing of its parent, and NTFS does not update the time there when an entry is added or deleted: a partial
         * remerge would skip a directory a file was deleted from.
         */
        private static BasicFileAttributes currentAttributes(Path dir, BasicFileAttributes listed) {
            try {
                return Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException e) {
                logger.debug("Cannot read the attributes of {}, using those of the listing", dir, e);
                return listed;
            }
        }

        private void addEntry(Path path, BasicFileAttributes attrs) {
            DirectoryContent parent = _inodeTree.get(rootRelativePath(path.getParent()));
            if (parent == null) {
                throw new IllegalStateException("parent of " + path + " was not visited");
            }
            String name = path.getFileName().toString();
            BasicFileAttributes existing = parent.inodes.get(name);
            if (existing == null || (attrs.isDirectory() && existing.isDirectory()
                    && attrs.lastModifiedTime().compareTo(existing.lastModifiedTime()) > 0)) {
                parent.inodes.put(name, attrs);
            } else if (!attrs.isDirectory() || !existing.isDirectory()) {
                // keep the copy of the first root, the one RootCollection.getFile() serves, and go on
                String message = String.format("File found in multiple roots: %s, using the copy of an earlier root",
                        path);
                logger.warn(message);
                _problems.accept(message);
            }
        }

        @Override
        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
            if (_cancelled.getAsBoolean()) {
                return FileVisitResult.TERMINATE;
            }
            try {
                addDir(dir, currentAttributes(dir, attrs));
                return FileVisitResult.CONTINUE;
            } catch (RuntimeException e) {
                // leave this directory out, go on with the rest
                logger.warn("Error processing directory {}", dir, e);
                _problems.accept("Error reading directory " + dir + " check permissions");
                return FileVisitResult.SKIP_SUBTREE;
            }
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
            if (_cancelled.getAsBoolean()) {
                return FileVisitResult.TERMINATE;
            }
            try {
                if (attrs.isSymbolicLink()) {
                    logger.warn("You have a symbolic link {} -- these are ignored by drftpd", file);
                    _problems.accept("You have a symbolic link " + file + " -- these are ignored by drftpd");
                } else if (attrs.isDirectory()) {
                    // only for a directory walkFileTree did not enter
                    addDir(file, attrs);
                } else {
                    addEntry(file, attrs);
                }
            } catch (RuntimeException e) {
                logger.warn("Error processing file {}", file, e);
                _problems.accept("Error getting file " + file + " check permissions");
            }
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
            if (exc != null) {
                // the listing stopped part way: what was read so far is kept
                logger.warn("Error listing directory {}", dir, exc);
                _problems.accept("Error listing directory " + dir + " check permissions");
            }
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(Path path, IOException exc) {
            // an unreadable directory, or a file deleted during the walk
            logger.warn("Error getting file {}", path, exc);
            _problems.accept("Error getting file " + path + " check permissions");
            try {
                BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (attrs.isDirectory()) {
                    // a directory that cannot be opened is listed empty, as the threaded remerge did
                    addDir(path, attrs);
                }
            } catch (IOException | RuntimeException e) {
                logger.debug("Cannot read the attributes of {} either", path, e);
            }
            return FileVisitResult.CONTINUE;
        }
    }
}
