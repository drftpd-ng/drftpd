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
package org.drftpd.rulescheck.master.event;

import org.drftpd.master.event.Event;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.rulescheck.master.metadata.StageResult;

/**
 * Published when a release fails a stage of the rules check.
 */
public class RulesCheckEvent extends Event {

    private final String _username;
    private final DirectoryHandle _directory;
    private final String _stage;
    private final StageResult _result;

    /**
     * @param username the user whose command started the check
     */
    public RulesCheckEvent(String username, DirectoryHandle directory, String stage, StageResult result) {
        super("RULESCHECK");
        _username = username;
        _directory = directory;
        _stage = stage;
        _result = result;
    }

    public String getUsername() {
        return _username;
    }

    public DirectoryHandle getDirectory() {
        return _directory;
    }

    public String getStage() {
        return _stage;
    }

    public StageResult getResult() {
        return _result;
    }
}
