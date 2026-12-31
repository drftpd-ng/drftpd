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
package org.drftpd.autonuke.master;

import org.drftpd.master.vfs.DirectoryHandle;

import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Holds a queue of items(Directory & NukeConfig) to scan
 *
 * @author scitz0
 */
public class DirsToCheck {
    private static DirsToCheck ref;
    private final ConcurrentLinkedQueue<DirectoryHandle> _dirsToCheck;
    private final ConcurrentLinkedQueue<HandOver> _handedOver = new ConcurrentLinkedQueue<>();

    /** A directory that only this type looks at, see {@link Config#isHandOverOnly()} */
    public record HandOver(DirectoryHandle dir, Class<? extends Config> type) {
    }

    private DirsToCheck() {
        _dirsToCheck = new ConcurrentLinkedQueue<>();
    }

    public static synchronized DirsToCheck getDirsToCheck() {
        if (ref == null)
            // it's ok, we can call this constructor
            ref = new DirsToCheck();
        return ref;
    }

    public ConcurrentLinkedQueue<DirectoryHandle> get() {
        return _dirsToCheck;
    }

    public void add(DirectoryHandle dir) {
        _dirsToCheck.add(dir);
    }

    public void del(String path) {
        _dirsToCheck.removeIf(dir -> dir.getPath().equals(path));
        _handedOver.removeIf(handOver -> handOver.dir().getPath().equals(path));
    }

    /** Has a directory checked by the entries of this type in autonuke.conf, and by no other type */
    public void handOver(DirectoryHandle dir, Class<? extends Config> type) {
        _handedOver.add(new HandOver(dir, type));
    }

    public ConcurrentLinkedQueue<HandOver> getHandedOver() {
        return _handedOver;
    }

    public int clear() {
        int dirsInList = _dirsToCheck.size();
        _dirsToCheck.clear();
        return dirsInList;
    }

    public boolean empty() {
        return _dirsToCheck.isEmpty();
    }

    public int size() {
        return _dirsToCheck.size();
    }
}
