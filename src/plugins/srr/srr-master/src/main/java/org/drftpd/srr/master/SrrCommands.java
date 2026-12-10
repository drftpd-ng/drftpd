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
package org.drftpd.srr.master;

import org.drftpd.master.commands.CommandInterface;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.ImproperUsageException;
import org.drftpd.master.vfs.DirectoryHandle;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * SITE SRR &lt;dir&gt;: builds or rebuilds the SRR file of a release.
 */
public class SrrCommands extends CommandInterface {

    private static final long WAIT_SECONDS = 120;

    public CommandResponse doSITE_SRR(CommandRequest request) throws ImproperUsageException {
        if (!request.hasArgument()) {
            throw new ImproperUsageException();
        }
        String arg = request.getArgument().trim();
        DirectoryHandle dir;
        try {
            dir = request.getCurrentDirectory().getDirectory(arg, request.getUserObject());
        } catch (Exception e) {
            return new CommandResponse(550, "No such directory: " + arg);
        }
        SrrManager manager;
        try {
            manager = SrrManager.getSrrManager();
        } catch (RuntimeException e) {
            return new CommandResponse(500, "The SRR plugin is not loaded");
        }
        Future<BuildResult> future = manager.submitManual(dir);
        if (future == null) {
            return new CommandResponse(500, "SRR building is disabled: srr.conf is invalid, see the master log");
        }
        try {
            BuildResult result = future.get(WAIT_SECONDS, TimeUnit.SECONDS);
            int code = result.getStatus() == BuildResult.Status.BUILT ? 200 : 550;
            return new CommandResponse(code, "SRR " + dir.getPath() + ": " + result);
        } catch (TimeoutException e) {
            return new CommandResponse(200, "SRR build of " + dir.getPath() + " still running, see the master log");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CommandResponse(500, "Interrupted");
        } catch (ExecutionException e) {
            return new CommandResponse(500, "SRR build failed: " + e.getCause());
        }
    }
}
