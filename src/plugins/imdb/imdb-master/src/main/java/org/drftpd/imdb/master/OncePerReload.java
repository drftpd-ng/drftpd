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
package org.drftpd.imdb.master;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * True once until the next reset (done on each config reload), so a warning is logged once per reload.
 */
final class OncePerReload {
    private final AtomicBoolean _done = new AtomicBoolean();

    /** @return true the first time it is called since creation or the last {@link #reset()} */
    boolean first() {
        return _done.compareAndSet(false, true);
    }

    void reset() {
        _done.set(false);
    }
}
