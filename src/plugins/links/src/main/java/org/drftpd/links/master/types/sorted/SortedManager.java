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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bushe.swing.event.annotation.AnnotationProcessor;
import org.bushe.swing.event.annotation.EventSubscriber;
import org.drftpd.common.extensibility.PluginDependencies;
import org.drftpd.common.extensibility.PluginInterface;
import org.drftpd.links.master.LinkManager;
import org.drftpd.links.master.LinkType;
import org.drftpd.master.event.ReloadEvent;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.zipscript.master.flac.event.FlacEvent;
import org.drftpd.zipscript.master.mp3.event.MP3Event;

/**
 * Creates the SORTED links when the metadata of a release becomes known: the zipscript's
 * {@link MP3Event} / {@link FlacEvent} (published once the ID3/FLAC info is stored on the release
 * directory) for genre, year and artist, the mediainfo plugin's MediaInfoEvent for language.
 * Removal on wipe/rmd and following renames, moves and nukes go through {@link LinkManager}.
 */
@PluginDependencies(refs = {LinkManager.class})
public class SortedManager implements PluginInterface {

    private static final Logger logger = LogManager.getLogger(SortedManager.class);

    private LinkManager _linkmanager;
    private Object _mediaInfoListener;

    @Override
    public void startPlugin() {
        AnnotationProcessor.process(this);
        loadManager();
        try {
            _mediaInfoListener = new SortedMediaInfoListener(this);
            AnnotationProcessor.process(_mediaInfoListener);
        } catch (LinkageError e) {
            _mediaInfoListener = null;
            logger.info("mediainfo plugin not available, SORTED sortby=language entries will stay empty");
        }
    }

    @Override
    public void stopPlugin(String reason) {
        AnnotationProcessor.unprocess(this);
        if (_mediaInfoListener != null) {
            AnnotationProcessor.unprocess(_mediaInfoListener);
        }
    }

    @EventSubscriber
    public void onReloadEvent(ReloadEvent event) {
        logger.info("Received reload event, reloading");
        loadManager();
    }

    private void loadManager() {
        _linkmanager = LinkManager.getLinkManager();
    }

    @EventSubscriber
    public void onMP3Event(MP3Event event) {
        createLinks(event.getDir(), true);
    }

    @EventSubscriber
    public void onFlacEvent(FlacEvent event) {
        createLinks(event.getDir(), true);
    }

    /**
     * @param tags true for the tag views (genre, year, artist), false for the language views
     */
    void createLinks(DirectoryHandle dir, boolean tags) {
        for (LinkType link : _linkmanager.getLinks()) {
            if (link instanceof Sorted && ((Sorted) link).getSortBy().isTag() == tags) {
                try {
                    link.doCreateLink(dir);
                } catch (RuntimeException e) {
                    logger.warn("Unable to create {} link for {}", link, dir.getPath(), e);
                }
            }
        }
    }
}
