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

    /*
     * The event's directory is the uploader's current directory, not always the file's parent
     * (STOR Sample/x.mkv from the release dir gives the release, which is fine; STOR Rel/Sample/x
     * from the section dir gives the section dir and no link is made until SITE FIXLINKS). The
     * event only carries the file name, not its path, so the parent cannot be found from it.
     */
    @EventSubscriber
    public void onMediaInfoEvent(MediaInfoEvent event) {
        _manager.createLinks(event.getDir(), false);
    }
}
