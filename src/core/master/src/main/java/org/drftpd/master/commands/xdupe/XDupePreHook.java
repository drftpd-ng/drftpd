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
package org.drftpd.master.commands.xdupe;

import org.drftpd.common.extensibility.CommandHook;
import org.drftpd.common.extensibility.HookType;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandRequestInterface;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.StandardCommandManager;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.util.FtpRequest;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;

import java.io.FileNotFoundException;
import java.util.Set;

public class XDupePreHook {
    @CommandHook(commands = {"doSTOR", "doPRET"}, priority = 10, type = HookType.PRE)
    public CommandRequestInterface doXDupeCheck(CommandRequest request) {
        DirectoryHandle dir = request.getCurrentDirectory();

        if (!request.hasArgument()) {
            // Syntax error, let the command handle it
            return request;
        }
        String fileName = uploadTarget(request.getCommand(), request.getArgument());
        if (fileName == null) {
            return request;
        }

        FileHandle f = dir.getNonExistentFileHandle(fileName);

        // XDUPE should only run if file exists.
        if (!f.exists()) {
            return request;
        }

        User user = request.getSession().getUserNull(request.getUser());
        int xdupe = request.getSession().getObjectInteger(XDupe.XDUPE);
        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_553_REQUESTED_ACTION_NOT_TAKEN_FILE_EXISTS");
        String mode1or4 = "";

        Set<FileHandle> files;
        try {
            files = dir.getFiles(user);
        } catch (FileNotFoundException e) {
            // 'dir' does not exist. let STOR handle the failure
            return request;
        }

        for (FileHandle file : files) {
            switch (xdupe) {
                case 1 -> {
                    if (file.getName().length() > 66)
                        response.addComment("X-DUPE: " + file.getName().substring(0, 65));
                    else if (file.getName().length() + mode1or4.length() > 66) {
                        response.addComment("X-DUPE: " + mode1or4);
                        mode1or4 = file.getName();
                    } else
                        mode1or4 = (mode1or4.length() > 0 ? mode1or4 + " " : "") + file.getName();
                    continue;
                }
                case 2 -> {
                    response.addComment("X-DUPE: " + (file.getName().length() > 66
                            ? file.getName().substring(0, 65)
                            : file.getName()));
                    continue;
                }
                case 3 -> {
                    response.addComment("X-DUPE: " + file.getName());
                    continue;
                }
                case 4 -> {
                    if (mode1or4.length() + file.getName().length() <= 1010)
                        mode1or4 = (mode1or4.length() > 0 ? mode1or4 + " " : "") + file.getName();
                }
            }
        }

        if (mode1or4.length() > 0)
            response.addComment("X-DUPE: " + mode1or4);

        request.setDeniedResponse(response);
        request.setAllowed(false);

        return request;
    }

    /**
     * The file an upload command targets: the whole argument of STOR, the rest of the line after "STOR" for
     * PRET STOR, null for anything else (PRET RETR, PRET LIST...: there is nothing to dupe-check). Names may
     * contain spaces, so the argument is not split on them.
     */
    static String uploadTarget(String command, String argument) {
        if (argument == null || argument.isBlank()) {
            return null;
        }
        if ("PRET".equalsIgnoreCase(command)) {
            FtpRequest pret = new FtpRequest(argument);
            if (!pret.getCommand().equals("STOR") || !pret.hasArgument()) {
                return null;
            }
            return pret.getArgument();
        }
        return argument;
    }
}
