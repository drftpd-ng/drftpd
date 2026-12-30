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

import org.drftpd.autonuke.master.AutoNukeHook;
import org.drftpd.autonuke.master.AutoNukeManager;
import org.drftpd.autonuke.master.DirsToCheck;
import org.drftpd.autonuke.master.DirsToNuke;
import org.drftpd.master.vfs.DirectoryHandle;

import java.util.List;

/**
 * The autonuke plugin. It can be missing on a site: nothing outside this class (and {@link RulesCheckConfig}, which only
 * autonuke loads) uses its classes.
 */
final class AutoNuker implements Nuker {

    @Override
    public String unavailable(DirectoryHandle release) {
        try {
            AutoNukeManager autonuke;
            try {
                autonuke = AutoNukeManager.getANC();
            } catch (RuntimeException e) {
                return "the autonuke plugin is not loaded";
            }
            List<RulesCheckConfig> types = autonuke.getConfigChain() == null ? List.of()
                    : autonuke.getConfigChain().getConfigs().stream().filter(c -> c instanceof RulesCheckConfig)
                    .map(c -> (RulesCheckConfig) c).filter(c -> c.covers(release)).toList();
            if (types.isEmpty()) {
                return "autonuke.conf has no RulesCheck type for this section";
            }
            if (types.stream().noneMatch(c -> c.isInTime(release))) {
                return "older than autonuke.conf allows (maxage or dated)";
            }
            return AutoNukeHook.isEligible(release) ? null : "autonuke.conf excludes this directory";
        } catch (LinkageError e) {
            return "the autonuke plugin is not installed";
        }
    }

    @Override
    public void queue(DirectoryHandle release) {
        if (!isQueued(release.getPath())) {
            DirsToCheck.getDirsToCheck().handOver(release, RulesCheckConfig.class);
        }
    }

    @Override
    public boolean isQueued(String path) {
        // Not the items of the other types: they say nothing about this one
        return DirsToCheck.getDirsToCheck().getHandedOver().stream().anyMatch(h -> h.type() == RulesCheckConfig.class
                && h.dir().getPath().equalsIgnoreCase(path))
                || DirsToNuke.getDirsToNuke().get().stream().anyMatch(n ->
                n.getHandOverType() == RulesCheckConfig.class && n.getDir().getPath().equalsIgnoreCase(path));
    }

    @Override
    public void onRemoval(Runnable listener) {
        try {
            DirsToNuke.getDirsToNuke().setRemovalListener(listener);
        } catch (LinkageError e) {
            // no autonuke plugin, so there is no queue
        }
    }
}
