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
package org.drftpd.master.event;

import org.drftpd.master.GlobalContext;

/**
 * Subscribes and unsubscribes the {@link EventSubscriber} methods of an object on the global
 * {@link EventService} ({@link GlobalContext#getEventService()}).
 */
public final class AnnotationProcessor {

    private AnnotationProcessor() {
    }

    /**
     * Subscribes every public {@link EventSubscriber} method of {@code subscriber}.
     * The object is held weakly; see {@link EventService#subscribe(Object)}.
     */
    public static void process(Object subscriber) {
        GlobalContext.getEventService().subscribe(subscriber);
    }

    /**
     * Removes every subscription of {@code subscriber}. Harmless if it has none.
     */
    public static void unprocess(Object subscriber) {
        GlobalContext.getEventService().unsubscribe(subscriber);
    }
}
