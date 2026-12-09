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
package org.drftpd.links.master.types.sorted;

import org.bushe.swing.event.annotation.EventSubscriber;
import org.drftpd.mediainfo.master.MediaInfoEvent;

/**
 * Subscribes to the mediainfo plugin's event in a class of its own, so that a missing mediainfo
 * plugin only disables the language views.
 */
class SortedMediaInfoListener {

    private final SortedManager _manager;

    SortedMediaInfoListener(SortedManager manager) {
        _manager = manager;
    }

    /** The event's directory is where the file was uploaded (the release or its Sample dir). */
    @EventSubscriber
    public void onMediaInfoEvent(MediaInfoEvent event) {
        _manager.createLinks(event.getDir(), false);
    }
}
