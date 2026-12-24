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

import org.drftpd.master.event.EventSubscriber;
import org.drftpd.mediainfo.master.MediaInfoEvent;

/**
 * Tells the plugin when mediainfo has read a file. Not in {@link RulesCheckManager}, which must load without mediainfo.
 */
public final class MediaInfoListener {

    private final RulesCheckManager _manager;

    MediaInfoListener(RulesCheckManager manager) {
        _manager = manager;
    }

    @EventSubscriber
    public void onMediaInfoEvent(MediaInfoEvent event) {
        _manager.onMediaRead(event.getDir());
    }
}
