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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.slave.LightRemoteInode;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Lists the directories of a slave for a remerge, all roots side by side: a directory is read in every root that has
 * it, then its subdirectories are walked, then its merged listing is handed over. So a listing is complete as soon as
 * it is handed over, whatever the number of roots, and only the directories from the start of the walk down to the
 * current one are in memory.
 * <p>
 * Every directory comes after all of its subdirectories: DirectoryHandle.remerge() on the master refuses a
 * subdirectory it does not know yet.
 * <p>
 * For a file found in several roots the copy of the first root is kept. An entry that cannot be read is reported and
 * left out (a directory that cannot be opened is listed empty); the walk goes on with the rest.
 */
public final class RemergeWalk {
    private static final Logger logger = LogManager.getLogger(RemergeWalk.class);

    /**
     * A directory, merged from all roots.
     *
     * @param path         the path on the master, "/" or "/a/b"
     * @param inodes       its entries, sorted by name only, case insensitive
     * @param lastModified the newest time of the directory in any root
     */
    public record Listing(String path, List<LightRemoteInode> inodes, long lastModified) {
    }

    private final List<Root> _roots;
    private final BooleanSupplier _cancelled;
    private final Consumer<String> _problems;
    private final Consumer<Listing> _listings;

    /**
     * @param cancelled asked all along the walk, which stops once it answers true
     * @param problems  gets a message for each entry that is left out
     * @param listings  gets each directory as soon as it and everything below it was walked
     */
    public RemergeWalk(Collection<Root> roots, BooleanSupplier cancelled, Consumer<String> problems,
                       Consumer<Listing> listings) {
        _roots = List.copyOf(roots);
        _cancelled = cancelled;
        _problems = problems;
        _listings = listings;
    }

    /**
     * Walks {@code basePath} ("/" for all, otherwise a master path such as "/a/b") and what is below it.
     *
     * @return false if no root has basePath: nothing was handed over then
     */
    public boolean walk(String basePath) {
        String relative = basePath.replaceAll("^/+|/+$", "");
        List<Path> dirs = new ArrayList<>();
        for (Root root : _roots) {
            try {
                Path rootPath = Paths.get(root.getPath()).toRealPath();
                Path start = rootPath.resolve(relative).normalize();
                if (!start.startsWith(rootPath)) {
                    throw new IllegalArgumentException(
                            String.format("Path %s is not part of root %s", basePath, rootPath));
                }
                if (Files.isDirectory(start, LinkOption.NOFOLLOW_LINKS)) {
                    dirs.add(start);
                }
            } catch (IOException e) {
                // one bad root does not stop the remerge of the others
                logger.error("Error listing root {}", root, e);
                _problems.accept("Error listing root " + root.getPath());
            }
        }
        return walk("/" + relative, dirs) != null;
    }

    /**
     * @param dirs the directory in each root that has it, in the order of the roots
     * @return the newest attributes of the directory, null if it is in no root any more or the walk was cancelled
     */
    private BasicFileAttributes walk(String path, List<Path> dirs) {
        DirectoryReader reader = new DirectoryReader();
        for (Path dir : dirs) {
            reader.read(dir);
        }
        if (reader._attributes == null) {
            return null;
        }
        String prefix = path.equals("/") ? path : path + "/";
        List<LightRemoteInode> inodes = new ArrayList<>(reader._entries.size());
        for (Map.Entry<String, Entry> named : reader._entries.entrySet()) {
            String name = named.getKey();
            Entry entry = named.getValue();
            BasicFileAttributes attributes = entry._attributes;
            if (attributes.isDirectory()) {
                attributes = walk(prefix + name, entry._dirs);
                if (_cancelled.getAsBoolean()) {
                    return null;
                }
                if (attributes == null) {
                    // deleted or moved since this directory was read, and not handed over: the master would refuse
                    // a listing that names a subdirectory it does not know
                    logger.debug("{}{} is gone, it is left out of this remerge", prefix, name);
                    continue;
                }
            }
            inodes.add(new LightRemoteInode(name, "drftpd", "drftpd", attributes.isDirectory(),
                    attributes.lastModifiedTime().toMillis(), attributes.size()));
        }
        if (_cancelled.getAsBoolean()) {
            return null;
        }
        _listings.accept(new Listing(path, inodes, reader._attributes.lastModifiedTime().toMillis()));
        return reader._attributes;
    }

    private void report(String message) {
        logger.warn(message);
        _problems.accept(message);
    }

    private static final class Entry {
        private final BasicFileAttributes _attributes;
        // for a directory: where it is, in the order of the roots
        private final List<Path> _dirs = new ArrayList<>(1);

        private Entry(BasicFileAttributes attributes) {
            _attributes = attributes;
        }
    }

    /**
     * Reads one directory, not what is below it, from one root after the other. Files.walkFileTree() is used rather
     * than a DirectoryStream because it gets the attributes of the entries from the listing where the system has them
     * there (Windows).
     */
    private final class DirectoryReader extends SimpleFileVisitor<Path> {
        // Names are compared without case, as the master does
        private final TreeMap<String, Entry> _entries = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        // the newest of all roots, null as long as no root has the directory
        private BasicFileAttributes _attributes;
        private Path _dir;

        private void read(Path dir) {
            _dir = dir;
            try {
                Files.walkFileTree(dir, Set.of(), 1, this);
            } catch (IOException e) {
                logger.warn("Error listing directory {}", dir, e);
                _problems.accept("Error listing directory " + dir + " check permissions");
            }
        }

        private void found(BasicFileAttributes attributes) {
            if (_attributes == null
                    || attributes.lastModifiedTime().compareTo(_attributes.lastModifiedTime()) > 0) {
                _attributes = attributes;
            }
        }

        /**
         * Only called for the directory itself. Its attributes are then read from the directory, not from the listing
         * of its parent: on Windows NTFS does not update the time there when an entry is added or deleted, and a
         * partial remerge would skip a directory a file was deleted from.
         */
        @Override
        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
            found(attributes);
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
            if (_cancelled.getAsBoolean()) {
                return FileVisitResult.TERMINATE;
            }
            if (file.equals(_dir)) {
                // no longer a directory
                return FileVisitResult.CONTINUE;
            }
            if (attributes.isSymbolicLink()) {
                report("You have a symbolic link " + file + " -- these are ignored by drftpd");
            } else {
                add(file, attributes);
            }
            return FileVisitResult.CONTINUE;
        }

        private void add(Path path, BasicFileAttributes attributes) {
            String name = path.getFileName().toString();
            Entry entry = _entries.get(name);
            if (entry == null) {
                entry = new Entry(attributes);
                _entries.put(name, entry);
            } else {
                boolean bothDirectories = attributes.isDirectory() && entry._attributes.isDirectory();
                String usedName = _entries.floorKey(name);
                if (!usedName.equals(name) && !(bothDirectories && isSameDirectory(path, usedName))) {
                    // the master takes both names for the same entry
                    report(String.format("Names that differ only by case: %s is ignored, %s is used", path, usedName));
                    return;
                }
                if (!bothDirectories) {
                    // keep the copy of the first root, the one RootCollection.getFile() serves, and go on
                    report(String.format("File found in multiple roots: %s, using the copy of an earlier root", path));
                    return;
                }
            }
            if (attributes.isDirectory()) {
                entry._dirs.add(path);
            }
        }

        /** Whether the file system of this root ignores case too: "rel" is then this root's part of "Rel". */
        private boolean isSameDirectory(Path dir, String otherName) {
            try {
                return Files.isSameFile(dir, dir.resolveSibling(otherName));
            } catch (IOException e) {
                return false;
            }
        }

        @Override
        public FileVisitResult visitFileFailed(Path path, IOException exc) {
            if (path.equals(_dir)) {
                if (exc instanceof NoSuchFileException) {
                    // deleted or moved since its parent was read, nothing is wrong
                    logger.debug("Directory {} is gone", path);
                    return FileVisitResult.CONTINUE;
                }
                try {
                    // a directory that cannot be opened is listed empty
                    BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS);
                    if (attributes.isDirectory()) {
                        found(attributes);
                    }
                } catch (IOException e) {
                    logger.debug("Cannot read the attributes of {} either", path, e);
                }
            }
            logger.warn("Error getting file {}", path, exc);
            _problems.accept("Error getting file " + path + " check permissions");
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
    }
}
