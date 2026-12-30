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

import java.util.Iterator;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Holds a queue of NukeItems to nuke
 *
 * @author scitz0
 */
public class DirsToNuke {
    private static DirsToNuke ref;
    private final ConcurrentLinkedQueue<NukeItem> _dirsToNuke;

    /** Told when a user removed items, see {@link #removedByUser()} */
    private volatile Runnable _removalListener;

    private DirsToNuke() {
        _dirsToNuke = new ConcurrentLinkedQueue<>();
    }

    public static synchronized DirsToNuke getDirsToNuke() {
        if (ref == null)
            // it's ok, we can call this constructor
            ref = new DirsToNuke();
        return ref;
    }

    public ConcurrentLinkedQueue<NukeItem> get() {
        return _dirsToNuke;
    }

    /**
     * For a plugin that keeps the releases it handed over in a file of its own.
     *
     * @param listener run after SITE DELQUEUE removed items, null for none
     */
    public void setRemovalListener(Runnable listener) {
        _removalListener = listener;
    }

    /** To be called after SITE DELQUEUE removed items. At once, because the master can be stopped right after it */
    public void removedByUser() {
        Runnable listener = _removalListener;
        if (listener != null) {
            listener.run();
        }
    }

    public boolean add(NukeItem ni) {
        for (NukeItem tmpni : _dirsToNuke) {
            if (tmpni.getDir().equals(ni.getDir()) && tmpni.getHandOverType() == ni.getHandOverType()) {
                // Dir already exist in nuke queue
                return false;
            }
        }
        _dirsToNuke.add(ni);
        return true;
    }

    /** Puts another item in place of this one, unless it was removed meanwhile */
    void replace(NukeItem from, NukeItem to) {
        // In this order, so that the directory is in the queue all the time
        _dirsToNuke.add(to);
        if (!_dirsToNuke.remove(from)) {
            _dirsToNuke.remove(to);
        }
    }

    public boolean del(DirectoryHandle dir) {
        return del(dir.getPath());
    }

    /** Removes the item of this directory, and those of the types that have an item of their own for it */
    public boolean del(String path) {
        boolean found = false;
        boolean foundShared = false;
        for (Iterator<NukeItem> iter = _dirsToNuke.iterator(); iter.hasNext(); ) {
            NukeItem ni = iter.next();
            DirectoryHandle dir = ni.getDir();
            if (ni.isSubdir()) {
                dir = dir.getParent();
            }
            boolean shared = ni.getHandOverType() == null;
            if (dir.getPath().equals(path) && !(shared && foundShared)) {
                iter.remove();
                found = true;
                foundShared |= shared;
            }
        }
        return found;
    }

    public int clear() {
        int itemsInList = _dirsToNuke.size();
        _dirsToNuke.clear();
        return itemsInList;
    }

    public boolean empty() {
        return _dirsToNuke.isEmpty();
    }

    public int size() {
        return _dirsToNuke.size();
    }
}
