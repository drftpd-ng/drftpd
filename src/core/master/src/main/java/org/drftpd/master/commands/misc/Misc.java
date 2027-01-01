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
package org.drftpd.master.commands.misc;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.*;
import org.drftpd.master.commands.dataconnection.DataConnectionHandler;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.Session;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.util.ReplacerUtils;

import java.util.*;
import java.util.Map.Entry;


/**
 * @version $Id$
 */
public class Misc extends CommandInterface {

    private static final Logger logger = LogManager.getLogger(Misc.class);

    private static final int HELP_NAMES_PER_LINE = 8;

    private StandardCommandManager _cManager;

    private ResourceBundle _bundle;


    public void initialize(String method, String pluginName, StandardCommandManager cManager) {
        super.initialize(method, pluginName, cManager);
        _cManager = cManager;
        _bundle = cManager.getResourceBundle();

    }

    /**
     * {@code ABOR <CRLF>}<br>
     * <p>
     * This command tells the server to abort the previous FTP
     * service command and any associated transfer of data.
     * No action is to be taken if the previous command
     * has been completed (including data transfer).  The control
     * connection is not to be closed by the server, but the data
     * connection must be closed.
     * Current implementation does not do anything. As here data
     * transfers are not multi-threaded.
     */
    public CommandResponse doABOR(CommandRequest request) {
        request.getSession().abortCommand();
        return new CommandResponse(226, request.getCommand().toUpperCase() + " command successful");
    }

    /**
     * {@code OPTS <SP> <command-name> [<SP> <command-options>] <CRLF>} (RFC 2389)<br>
     * Recognised:
     * <ul>
     * <li>{@code OPTS UTF8 ON} (RFC 2640 practice). The control connection is byte transparent
     * (ISO-8859-1 in, ISO-8859-1 out, no transcoding), so UTF-8 encoded pathnames sent by a client are
     * passed through and returned unchanged. Because of that UTF8 is intentionally not advertised in
     * FEAT and it can not be switched off.</li>
     * <li>{@code OPTS EPSV ADDRESS [ON|OFF]} (docs/rfc/0007-epsv-address-extension.md): lets EPSV name
     * the slave that serves a file transfer, for the rest of the session. Accepted before and after
     * login, and after EPSV ALL.</li>
     * </ul>
     */
    public CommandResponse doOPTS(CommandRequest request) {
        return optsResponse(request.hasArgument() ? request.getArgument() : null, request.getSession());
    }

    /**
     * Builds the reply for an OPTS command with the given argument string (may be null), without a
     * session to change. For tests.
     */
    static CommandResponse optsResponse(String argument) {
        return optsResponse(argument, null);
    }

    /**
     * Builds the reply for an OPTS command with the given argument string (may be null), and applies
     * a session setting to the session, if there is one.
     */
    static CommandResponse optsResponse(String argument, Session session) {
        if (argument == null || argument.trim().isEmpty()) {
            return new CommandResponse(501, "Syntax error in parameters or arguments");
        }
        String[] parts = argument.trim().split("[ \\t]+");
        if (parts[0].equalsIgnoreCase("EPSV")) {
            return optsEpsv(parts, session);
        }
        if (!parts[0].equalsIgnoreCase("UTF8")) {
            return new CommandResponse(501, "OPTS is not implemented for " + parts[0].toUpperCase());
        }
        if (parts.length == 2 && parts[1].equalsIgnoreCase("ON")) {
            return new CommandResponse(200, "UTF8 set to on");
        }
        if (parts.length == 2 && parts[1].equalsIgnoreCase("OFF")) {
            return new CommandResponse(504, "UTF8 can not be turned off, pathnames are passed through unchanged");
        }
        return new CommandResponse(501, "Syntax error in parameters or arguments");
    }

    /** {@code OPTS EPSV ADDRESS [ON|OFF]}, ON when the argument is left out. */
    private static CommandResponse optsEpsv(String[] parts, Session session) {
        if (parts.length < 2 || parts.length > 3 || !parts[1].equalsIgnoreCase("ADDRESS")) {
            return new CommandResponse(501, "Syntax: OPTS EPSV ADDRESS [ON|OFF]");
        }
        boolean on;
        if (parts.length == 2 || parts[2].equalsIgnoreCase("ON")) {
            on = true;
        } else if (parts[2].equalsIgnoreCase("OFF")) {
            on = false;
        } else {
            return new CommandResponse(501, "Syntax: OPTS EPSV ADDRESS [ON|OFF]");
        }
        if (session != null) {
            session.setObject(DataConnectionHandler.EPSV_ADDRESS, on);
        }
        return new CommandResponse(200, on ? "EPSV ADDRESS enabled" : "EPSV ADDRESS disabled");
    }

    // LIST;NLST;RETR;STOR
    public CommandResponse doFEAT(CommandRequest request) {
        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
        ArrayList<String> featFound = new ArrayList<>();
        conn.printOutput("211-Extensions supported:\r\n");

        for (CommandInstanceContainer container : _cManager.getCommandHandlersMap().values()) {
            CommandInterface hnd = container.getCommandInterfaceInstance();
            String[] feat = hnd.getFeatReplies();
            if (feat == null) {
                continue;
            }

            for (String aFeat : feat) {
                if (!featFound.contains(aFeat)) {
                    conn.printOutput(" " + aFeat + "\r\n");
                    featFound.add(aFeat);
                }
            }
        }

        conn.printOutput("211 End\r\n");

        return null;
    }

    /**
     * {@code ALLO <SP> <decimal-integer> [<SP> R <SP> <decimal-integer>] <CRLF>}<br>
     * <p>
     * Reserves storage before an upload. Nothing has to be reserved here, so the argument is ignored
     * (RFC 959 section 4.1.3).
     */
    public CommandResponse doALLO(CommandRequest request) {
        return new CommandResponse(202, "No storage allocation necessary.");
    }

    /**
     * {@code HELP [<SP> <string>] <CRLF>}<br>
     * <p>
     * Without an argument, lists the FTP commands this user may use. With a command name, says whether
     * this user may use it. The SITE commands are left to SITE HELP.
     * <p>
     * The argument is never sent back: a name in a reply always comes from the commands configuration.
     */
    public CommandResponse doHELP(CommandRequest request) {
        String argument = request.hasArgument() ? request.getArgument().trim().toLowerCase(Locale.ROOT) : "";
        if (argument.equals("site") || argument.startsWith("site ")) {
            return new CommandResponse(214, "Use SITE HELP for the SITE commands.");
        }
        List<String> allowed = allowedCommands(request);
        if (!argument.isEmpty()) {
            int index = allowed.indexOf(argument.toUpperCase(Locale.ROOT));
            // the same reply for an unknown command and a refused one
            return index < 0 ? StandardCommandManager.genericResponse("RESPONSE_502_COMMAND_NOT_IMPLEMENTED")
                    : new CommandResponse(214, "The " + allowed.get(index) + " command is supported.");
        }
        CommandResponse response = new CommandResponse(214, "Use SITE HELP for the SITE commands.");
        response.addComment("The following commands are recognized:");
        for (int i = 0; i < allowed.size(); i += HELP_NAMES_PER_LINE) {
            response.addComment(String.join(" ", allowed.subList(i, Math.min(i + HELP_NAMES_PER_LINE, allowed.size()))));
        }
        return response;
    }

    /** The loaded non-SITE commands whose perms let this user run them, upper case and sorted. */
    private List<String> allowedCommands(CommandRequest request) {
        User user = request.getSession().getUserNull(request.getUser());
        List<String> allowed = new ArrayList<>();
        for (Map.Entry<String, Properties> command : request.getSession().getCommands().entrySet()) {
            String name = command.getKey();
            if (name.equals("site") || name.startsWith("site ")
                    || !_cManager.getCommandHandlersMap().containsKey(name)) {
                continue;
            }
            // the check of PermissionPreHook
            CommandRequest check = new CommandRequest(name, null, request.getCurrentDirectory(), request.getUser(),
                    request.getSession(), command.getValue());
            if (check.getPermission().check(user)) {
                allowed.add(name.toUpperCase(Locale.ROOT));
            }
        }
        Collections.sort(allowed);
        return allowed;
    }

    public CommandResponse doSITE_STAT(CommandRequest request) {
        if (request.hasArgument()) {
            return StandardCommandManager.genericResponse("RESPONSE_504_COMMAND_NOT_IMPLEMENTED_FOR_PARM");
        }

        /* TODO maybe think of another way of doing this so as to not pull in
         * BaseFtpConnection
         */
        // The status line describes an FTP connection; other sessions (e.g. the IRC bot, which also
        // maps "stat" to this method) have none.
        if (!(request.getSession() instanceof BaseFtpConnection conn)) {
            return new CommandResponse(500, "This command is only available over FTP.");
        }

        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        response.addComment(conn.status());

        return response;
    }

    public CommandResponse doSITE_TIME(CommandRequest request) {
        if (request.hasArgument()) {
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        return new CommandResponse(200, "Server time is: " + new Date());
    }

    public CommandResponse doSITE_HELP(CommandRequest request) {
        /* TODO: the old implementation would check whether the issuing
         * user had permissions for the command before giving specific
         * help or listing that command in general help, this implementation
         * currently does not.
         */
        if (request.hasArgument()) {
            CommandResponse response;
            Properties cmdProperties = request.getSession().getCommands().get(request.getArgument());
            if (cmdProperties == null) {
                response = StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
                response.addComment("The " + request.getArgument() + " command does not exist");
                return response;
            }
            response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
            String helpString = cmdProperties.getProperty("help.specific");
            if (helpString == null) {
                response.addComment("Bug your siteop to add help for the \""
                        + request.getArgument() + "\" command");
            } else {
                Map<String, Object> env = new HashMap<>();
                env.put("command", request.getArgument().toUpperCase());
                String message = ReplacerUtils.jprintf(helpString, env);
                response.addComment(message);
            }
            return response;
        }
        // global list of commands with help
        HashMap<String, String> helpInfo = new HashMap<>();
        HashMap<String, Properties> cmdProperties = request.getSession().getCommands();
        // find which commands we should ignore
        String noHelp = request.getProperties().getProperty("nohelp");
        ArrayList<String> noHelpCommands = new ArrayList<>();
        if (noHelp != null) {
            StringTokenizer st = new StringTokenizer(noHelp, ",");
            while (st.hasMoreTokens()) {
                noHelpCommands.add(st.nextToken().toLowerCase());
            }
        }
        // find the longest command to enable padding
        int cmdLength = 0;
        for (String cmd : _cManager.getCommandHandlersMap().keySet()) {
            if (cmd.length() > cmdLength && !noHelpCommands.contains(cmd)) {
                cmdLength = cmd.length();
            }
        }
        String pad = " ".repeat(cmdLength);
        for (Entry<String, Properties> cmd : cmdProperties.entrySet()) {
            String helpString = cmd.getValue().getProperty("help");
            if (helpString == null) {
                if (!noHelpCommands.contains(cmd.getKey())) {
                    helpString = cmd.getKey() + " does not have any help, bug your siteop";
                }
            }
            try {
                if (helpString != null) {
                    helpInfo.put(cmd.getKey(), pad.substring(cmd.getKey().length()) + cmd.getKey() + " : " + helpString);
                }
            } catch (StringIndexOutOfBoundsException e) {
                /* This really should not happen anymore but will leave
                 * this check for now
                 */
                logger.error("Help command pad string too short");
            }
        }
        ArrayList<String> sortedList = new ArrayList<>(helpInfo.keySet());
        Collections.sort(sortedList);
        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        try {
            response.addComment(_bundle.getString("help.header"));
        } catch (MissingResourceException e) {
            response.addComment("Help has no header");
        }
        for (String cmd : sortedList) {
            response.addComment(helpInfo.get(cmd));
        }
        try {
            response.addComment(_bundle.getString("help.footer"));
        } catch (MissingResourceException e) {
            response.addComment("Help has no footer");
        }
        return response;
    }

    public CommandResponse doSITE_VERS(CommandRequest request) {
        return new CommandResponse(200, GlobalContext.VERSION);
    }
}
