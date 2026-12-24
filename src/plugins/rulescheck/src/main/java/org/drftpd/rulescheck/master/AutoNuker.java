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
            if (autonuke.getConfigChain() == null || autonuke.getConfigChain().getConfigs().stream()
                    .noneMatch(c -> c instanceof RulesCheckConfig rules && rules.covers(release))) {
                return "autonuke.conf has no RulesCheck type for this section";
            }
            return AutoNukeHook.isEligible(release) ? null : "autonuke.conf excludes this directory";
        } catch (LinkageError e) {
            return "the autonuke plugin is not installed";
        }
    }

    @Override
    public void queue(DirectoryHandle release) {
        if (!isQueued(release.getPath())) {
            DirsToCheck.getDirsToCheck().add(release);
        }
    }

    @Override
    public boolean isQueued(String path) {
        return DirsToCheck.getDirsToCheck().get().stream().anyMatch(d -> d.getPath().equalsIgnoreCase(path))
                || DirsToNuke.getDirsToNuke().get().stream().anyMatch(n ->
                (n.isSubdir() ? n.getDir().getParent() : n.getDir()).getPath().equalsIgnoreCase(path));
    }
}
