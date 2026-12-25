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
package org.drftpd.master.sitebot.plugins.sysop;

import org.drftpd.common.extensibility.CommandHook;
import org.drftpd.common.extensibility.HookType;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.StandardCommandManager;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.ClientName;
import org.drftpd.master.sitebot.plugins.sysop.event.SysopEvent;
import org.drftpd.master.util.LogMasker;

import java.util.Map;

public class SysopPostHook {

    /** Handler methods of the commands that take a password -> how their message is built */
    private static final Map<String, String> PASSWORD_HANDLERS = Map.of(
            "doSITE_CHPASS", "CHPASS",
            "doSITE_ADDUSER", "ADDUSER",
            "doSITE_GADDUSER", "GADDUSER",
            "doSITE_PASSWD", "PASSWD");

    @CommandHook(commands = {"doPASS", "doIDNT", "doUSER"}, type = HookType.POST)
    public void doLOGINPostHook(CommandRequest request, CommandResponse response) {
        String user;
        String cmd = request.getCommand().toUpperCase();

        if (cmd.equals("IDNT") && response == null) {
            response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        }

        String code = String.valueOf(response.getCode());
        String message = cmd;
        if (cmd.equals("USER")) {
            user = request.getArgument();
            if (response.getCode() == 232) {
                // logged in by a client certificate, there is no PASS
                message = "LOGIN";
            }
        } else if (cmd.equals("PASS")) {
            user = ((BaseFtpConnection) request.getSession()).getUserNullUnchecked().getName();
            message = "LOGIN";
        } else { // IDNT
            user = response.getUser();
        }
        // 4XX and 5XX = failed
        if (code.startsWith("5") || code.startsWith("4")) {
            if (showFailed(cmd)) {
                GlobalContext.getEventService().publishAsync(new SysopEvent(user, message,
                        response.getMessage(), true, false));
            }
        } else {
            if (showSuccessful(cmd)) {
                GlobalContext.getEventService().publishAsync(new SysopEvent(user, message,
                        response.getMessage(), true, true));
            }
            // After the login message, for a client that sent CLNT before it logged in
            if (message.equals("LOGIN")) {
                announceClient(request);
            }
        }
    }

    /**
     * CLNT sent after the login. NOOP uses the same handler method.
     */
    @CommandHook(commands = "doDUMMY", type = HookType.POST)
    public void doCLNTPostHook(CommandRequest request, CommandResponse response) {
        if ("CLNT".equalsIgnoreCase(request.getCommand())) {
            announceClient(request);
        }
    }

    private void announceClient(CommandRequest request) {
        if (!SysopManager.showClient() || !(request.getSession() instanceof BaseFtpConnection conn)) {
            return;
        }
        String client = ClientName.takeForAnnounce(conn);
        if (client != null) {
            GlobalContext.getEventService().publishAsync(SysopEvent.client(conn.getUsername(), client));
        }
    }

    @CommandHook(commands = {"doSITE_ADDIP", "doSITE_ADDUSER", "doSITE_BAN", "doSITE_CHANGEUSER", "doSITE_CHGRP",
            "doSITE_CHPASS", "doSITE_DELIP", "doSITE_DELUSER", "doSITE_GADDUSER", "doSITE_GIVE", "doSITE_GRPREN",
            "doSITE_KICK", "doSITE_PASSWD", "doSITE_PURGE", "doSITE_READD", "doSITE_RENUSER", "doSITE_TAGLINE",
            "doSITE_TAKE", "doSITE_UNBAN", "doSITE_CHANGEGROUP", "doSITE_ADDGROUP", "doSITE_DELGROUP",
            "doSITE_CHANGEGROUPADMIN",}, type = HookType.POST)
    public void doSITEPostHook(CommandRequest request, CommandResponse response) {
        String cmd = request.getCommand().toUpperCase();
        if (cmd.startsWith("SITE ")) {
            cmd = cmd.substring(5);
        }
        String method = request.getProperties() == null ? null : request.getProperties().getProperty("method");
        String message = formatMessage(cmd, method, request.getCommand(), request.getArgument());
        if (message == null) {
            return;
        }
        String code = String.valueOf(response.getCode());
        if ((code.startsWith("5") || code.startsWith("4")) && !code.startsWith("530") && showFailed(cmd)) {
            GlobalContext.getEventService().publishAsync(new SysopEvent(request.getUser(), message, response.getMessage(),
                    false, false));
        } else if (showSuccessful(cmd)) {
            GlobalContext.getEventService().publishAsync(new SysopEvent(request.getUser(), message, response.getMessage(),
                    false, true));
        }
    }

    /**
     * Builds the sysop message for a SITE command without its password. The commands that
     * take a password are recognised by their handler method, as their name can be changed
     * in the commands configuration.
     *
     * @param cmd     the command name without "SITE ", upper case
     * @param method  the handler method of the command, may be null
     * @param command the command as dispatched
     * @param arg     the argument, may be null
     * @return the message, or null if nothing should be announced
     */
    static String formatMessage(String cmd, String method, String command, String arg) {
        String kind = method == null ? null : PASSWORD_HANDLERS.get(method);
        if (kind == null) {
            kind = cmd;
        }
        switch (kind) {
            case "CHPASS", "ADDUSER" -> {
                int i = arg == null ? -1 : arg.indexOf(" ");
                if (i == -1) {
                    //Syntax check to not throw an StringIndexOutOfBoundsException
                    return null;
                }
                return cmd + " " + arg.substring(0, i);
            }
            case "GADDUSER" -> {
                String[] arguments = arg == null ? new String[0] : arg.split(" ");
                if (arguments.length < 2) {
                    //Syntax check to not throw an ArrayIndexOutOfBoundsException
                    return null;
                }
                return cmd + " " + arguments[0] + " " + arguments[1];
            }
            case "PASSWD" -> {
                return cmd + " ********";
            }
            default -> {
                return cmd + " " + LogMasker.maskArgument(method, command, arg);
            }
        }
    }

    private boolean showSuccessful(String cmd) {
        Integer value = SysopManager.CONFIG.get(cmd);
        return value == null || value == 0 || value == 2;
    }

    private boolean showFailed(String cmd) {
        Integer value = SysopManager.CONFIG.get(cmd);
        return value == null || value == 0 || value == 3;
    }
}
