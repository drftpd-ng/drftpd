/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 3
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.imdb.master.hooks;

import org.drftpd.common.extensibility.CommandHook;
import org.drftpd.common.extensibility.HookType;
import org.drftpd.imdb.common.IMDBInfo;
import org.drftpd.imdb.master.IMDBConfig;
import org.drftpd.imdb.master.IMDBPrintThread;
import org.drftpd.imdb.master.IMDBUtils;
import org.drftpd.imdb.master.vfs.IMDBVFSDataNFO;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.dataconnection.DataConnectionHandler;
import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.ObjectNotValidException;

import java.io.FileNotFoundException;

/**
 * @author scitz0
 */
public class IMDBPostHook {

    @CommandHook(commands = "doSTOR", priority = 100, type = HookType.POST)
    public void imdb(CommandRequest request, CommandResponse response) {
        if (response.getCode() != 226) {
            // STOR Failed, skip
            return;
        }

        String fileName = request.getArgument();
        if (!fileName.toLowerCase().endsWith(".nfo") || fileName.toLowerCase().endsWith("imdb.nfo"))
            return;

        // The directory the file was uploaded to, not the client's current directory:
        // STOR accepts absolute paths and paths relative to the current directory.
        DirectoryHandle workingDir = uploadDirectory(request, response);
        if (workingDir.isRoot()) {
            // The root directory is not part of any section
            return;
        }

        // The file was queued when it was created, before its data arrived: if it was read since then
        // it was still empty. Nothing happens if it is still queued. Must come before the announce
        // thread, which waits while the NFO is queued.
        IMDBConfig.getInstance().queueNfo(fileName, workingDir);

        if (!fileName.endsWith(".nfo")) {
            // Announced only with a lower case extension, as before
            return;
        }

        SectionInterface sec = GlobalContext.getGlobalContext().getSectionManager().lookup(workingDir);
        if (!IMDBUtils.containSection(sec, IMDBConfig.getInstance().getRaceSections())) {
            return;
        }

        // Spawn an IMDBPrintThread and exit.
        // This so its not stalling nfo upload
        IMDBPrintThread imdb = new IMDBPrintThread(workingDir, sec);
        imdb.start();
    }

    /**
     * Search IMDB by the name of a new release directory (search.enabled=true, RFC 0002).
     */
    @CommandHook(commands = "doMKD", priority = 1000, type = HookType.POST)
    public void searchOnMKD(CommandRequest request, CommandResponse response) {
        if (response.getCode() != 257 || IMDBConfig.getInstance().getNameSearch() == null) {
            return;
        }
        DirectoryHandle dir;
        try {
            dir = request.getCurrentDirectory().getDirectoryUnchecked(request.getArgument());
        } catch (FileNotFoundException | ObjectNotValidException e) {
            return;
        }
        IMDBConfig.getInstance().queueNameSearch(dir, true);
    }

    /**
     * Resolves the directory that holds the file targeted by a STOR command.
     * Uses the transferred file when the command recorded it and otherwise resolves the
     * argument against the current directory, like the STOR command itself does.
     */
    static DirectoryHandle uploadDirectory(CommandRequest request, CommandResponse response) {
        FileHandle transferFile = response.getObject(DataConnectionHandler.TRANSFER_FILE, null);
        if (transferFile != null) {
            return transferFile.getParent();
        }
        return request.getCurrentDirectory().getNonExistentFileHandle(request.getArgument()).getParent();
    }

    @CommandHook(commands = {"doDELE", "doSITE_WIPE"}, priority = 10, type = HookType.POST)
    public void cleanup(CommandRequest request, CommandResponse response) {
        if (response.getCode() != 250 && response.getCode() != 200) {
            // DELE/WIPE failed, abort cleanup
            return;
        }
        String deleFileName;
        deleFileName = request.getArgument().toLowerCase();
        if (deleFileName.endsWith(".nfo") && !deleFileName.endsWith("imdb.nfo")) {
            try {
                DirectoryHandle dir = request.getCurrentDirectory();
                IMDBInfo stored = new IMDBVFSDataNFO(dir).getIMDBInfoFromCache();
                // Data found by name search does not depend on the NFO
                if (stored == null || !stored.isFromSearch()) {
                    dir.removePluginMetaData(IMDBInfo.IMDBINFO);
                }
            } catch (FileNotFoundException e) {
                // No inode to remove imdb info from
            }
        }
    }
}
