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
package org.drftpd.rulescheck.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.io.JsonData;
import org.drftpd.master.io.SafeFileOutputStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The releases waiting for their final packaging result, by path (without case, like the VFS). Kept in a file, so a
 * restart of the master does not lose them.
 */
class SettleQueue {

    private static final Logger logger = LogManager.getLogger(SettleQueue.class);

    private final Path _file;
    private final Map<String, PendingCheck> _byPath = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private boolean _changed;

    /** One write at a time. Not the monitor of the queue: the event thread must not wait for the disk */
    private final Object _writeLock = new Object();

    SettleQueue(Path file) {
        _file = file;
    }

    /** @return false if there are max others already */
    synchronized boolean add(PendingCheck check, int max) {
        if (!_byPath.containsKey(check.getPath()) && _byPath.size() >= max) {
            return false;
        }
        _byPath.put(check.getPath(), check);
        _changed = true;
        return true;
    }

    /** @return the entries whose time has come. They stay in the queue until they are replaced or removed */
    synchronized List<PendingCheck> due(long now) {
        return _byPath.values().stream().filter(check -> check.getDue() <= now).toList();
    }

    synchronized PendingCheck get(String path) {
        return _byPath.get(path);
    }

    synchronized int size() {
        return _byPath.size();
    }

    /**
     * Replaces an entry, or removes it. Does nothing if the entry changed since it was read: the release was renamed or
     * completed again meanwhile, and the new entry stays.
     *
     * @param to null to remove
     */
    synchronized void replace(PendingCheck from, PendingCheck to) {
        if (_byPath.get(from.getPath()) != from) {
            return;
        }
        if (to == null) {
            _byPath.remove(from.getPath());
        } else {
            _byPath.put(from.getPath(), to);
        }
        _changed = true;
    }

    /** A directory was renamed or moved: a release, or a directory above it */
    synchronized void moved(String from, String to) {
        for (PendingCheck check : new ArrayList<>(_byPath.values())) {
            String path = check.getPath();
            if (path.equalsIgnoreCase(from) || path.regionMatches(true, 0, from + "/", 0, from.length() + 1)) {
                _byPath.remove(path);
                String newPath = to + path.substring(from.length());
                _byPath.put(newPath, check.at(newPath));
                _changed = true;
            }
        }
    }

    /** Reads the file. One that cannot be read is logged, and the queue starts empty */
    synchronized void load() {
        _byPath.clear();
        _changed = false;
        try (InputStream in = Files.newInputStream(_file)) {
            for (Object o : JsonData.read(in, ArrayList.class)) {
                if (o instanceof PendingCheck check && check.getPath() != null) {
                    _byPath.put(check.getPath(), check);
                }
            }
        } catch (NoSuchFileException e) {
            // nothing was waiting
        } catch (IOException | RuntimeException e) {
            logger.error("{} cannot be read: releases that were waiting for their packaging result keep the"
                    + " provisional one", _file, e);
        }
    }

    /** Writes the file if something changed */
    void save() {
        synchronized (_writeLock) {
            List<PendingCheck> checks;
            synchronized (this) {
                if (!_changed) {
                    return;
                }
                _changed = false;
                checks = new ArrayList<>(_byPath.values());
            }
            try {
                write(checks);
            } catch (IOException | RuntimeException e) {
                logger.error("{} cannot be written", _file, e);
                synchronized (this) {
                    _changed = true;
                }
            }
        }
    }

    void write(List<PendingCheck> checks) throws IOException {
        try (OutputStream out = new SafeFileOutputStream(_file.toFile())) {
            JsonData.write(out, new ArrayList<>(checks));
        }
    }
}
