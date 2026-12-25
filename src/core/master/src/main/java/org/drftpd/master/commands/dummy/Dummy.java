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
package org.drftpd.master.commands.dummy;


import org.drftpd.master.commands.*;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.ClientName;

import java.util.ArrayList;
import java.util.Map;

/**
 * returns 200 Command OK on all commands
 * <p>
 * CLNT is mapped here: its argument is kept as the name of the client, see {@link ClientName}. It is done
 * here so that the CLNT entry of an existing commands configuration keeps working.
 *
 * @author mog
 * @version $Id$
 */
public class Dummy extends CommandInterface {

    private StandardCommandManager _cManager;

    public void initialize(String method, String pluginName, StandardCommandManager cManager) {
        super.initialize(method, pluginName, cManager);
        _cManager = cManager;
    }

    public CommandResponse doDUMMY(CommandRequest request) {
        if ("CLNT".equalsIgnoreCase(request.getCommand()) && request.getSession() instanceof BaseFtpConnection conn) {
            ClientName.received(conn, request.getArgument());
        }
        return StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
    }

    private ArrayList<String> getHandledCommands(Class<?> class1) {
        ArrayList<String> list = new ArrayList<>();

        for (Map.Entry<String, CommandInstanceContainer> element : _cManager.getCommandHandlersMap().entrySet()) {
            if (element.getValue().getCommandInterfaceInstance().getClass().equals(class1)) {
                list.add(element.getKey().toUpperCase());
            }
        }
        return list;
    }

    public String[] getFeatReplies() {
        return getHandledCommands(getClass()).toArray(new String[0]);
    }
}
