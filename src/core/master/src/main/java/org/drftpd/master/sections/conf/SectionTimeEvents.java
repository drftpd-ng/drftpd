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
package org.drftpd.master.sections.conf;

import org.drftpd.master.cron.TimeEventInterface;
import org.drftpd.master.sections.SectionInterface;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

/**
 * Keeps the TimeManager registrations of the sections (the dated ones) in sync with the sections
 * that are currently loaded. Every sections reload creates new section objects, so the registrations
 * of the previous ones have to be removed or each reload would make the time events fire once more.
 */
final class SectionTimeEvents {

    private final Consumer<TimeEventInterface> _add;
    private final Consumer<TimeEventInterface> _remove;
    private List<TimeEventInterface> _registered = new ArrayList<>();

    SectionTimeEvents(Consumer<TimeEventInterface> add, Consumer<TimeEventInterface> remove) {
        _add = add;
        _remove = remove;
    }

    /**
     * Unregisters the previously registered sections and registers those of <code>sections</code>
     * that are time events.
     */
    synchronized void replace(Collection<? extends SectionInterface> sections) {
        for (TimeEventInterface old : _registered) {
            _remove.accept(old);
        }
        List<TimeEventInterface> registered = new ArrayList<>();
        for (SectionInterface section : sections) {
            if (section instanceof TimeEventInterface event) {
                _add.accept(event);
                registered.add(event);
            }
        }
        _registered = registered;
    }
}
