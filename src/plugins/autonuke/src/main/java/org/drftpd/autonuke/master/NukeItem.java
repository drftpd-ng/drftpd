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

/**
 * Item that holds nuke data
 *
 * @author scitz0
 */
public class NukeItem {
    private final long _time;
    private final DirectoryHandle _dir;
    private final String _reason;
    private final int _mult;
    private final boolean _isSubdir;
    private final boolean _debug;
    private final Config _config;
    private final long _created;

    public NukeItem(long time, DirectoryHandle dir, String reason, int mult, boolean isSubdir, boolean debug) {
        this(time, dir, reason, mult, isSubdir, debug, null, 0L);
    }

    /**
     * @param config  the type that made this item, null if not known
     * @param created when the release directory was created, to tell it from another one with the same name
     */
    public NukeItem(long time, DirectoryHandle dir, String reason, int mult, boolean isSubdir, boolean debug,
                    Config config, long created) {
        _time = time;
        _dir = dir;
        _reason = reason;
        _mult = mult;
        _isSubdir = isSubdir;
        _debug = debug;
        _config = config;
        _created = created;
    }

    public Config getConfig() {
        return _config;
    }

    /**
     * @return the type that alone decides about this item, see {@link Config#isHandOverOnly()}. Null for an item of the
     * other types, which all share one item for a directory
     */
    public Class<? extends Config> getHandOverType() {
        return _config != null && _config.isHandOverOnly() ? _config.getClass() : null;
    }

    /**
     * @return whether the release directory was created after the one of the other item. The creation time of a
     * directory only goes back, when something older is moved into it, so changing a release does not make it newer
     */
    boolean isNewerDirThan(NukeItem other) {
        return _created > other._created;
    }

    /** @return this item, due at that time */
    NukeItem dueAt(long time) {
        return new NukeItem(time, _dir, _reason, _mult, _isSubdir, _debug, _config, _created);
    }

    public long getTime() {
        return _time;
    }

    public DirectoryHandle getDir() {
        return _dir;
    }

    public String getReason() {
        return _reason;
    }

    public int getMultiplier() {
        return _mult;
    }

    public boolean isSubdir() {
        return _isSubdir;
    }

    public boolean debug() {
        return _debug;
    }
}
