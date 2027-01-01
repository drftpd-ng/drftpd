/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.master.util;

import java.io.Serializable;
import java.util.Locale;

/**
 * One line sent by an FTP client, split into its command and its argument.
 * For SITE, the command is made of SITE and its subcommand together.
 */
public class FtpRequest implements Serializable {

    private static final long serialVersionUID = 1L;

    private final String commandLine;
    private final String command;
    private final String argument;

    public FtpRequest(String line) {
        commandLine = line.trim();

        // Position of the space that separates the command from the argument
        int split = commandLine.indexOf(' ');
        if (split == 4 && commandLine.regionMatches(true, 0, "SITE", 0, 4)) {
            // The subcommand belongs to the command, so use the second space
            split = commandLine.indexOf(' ', split + 1);
        }

        if (split < 0) {
            command = commandLine.toUpperCase(Locale.ROOT);
            argument = null;
        } else {
            command = commandLine.substring(0, split).toUpperCase(Locale.ROOT);
            argument = commandLine.substring(split + 1);
        }
    }

    public String getCommandLine() {
        return commandLine;
    }

    public String getCommand() {
        return command;
    }

    public String getArgument() {
        return argument;
    }

    public boolean hasArgument() {
        return argument != null;
    }
}
