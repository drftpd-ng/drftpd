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
package org.drftpd.master.util;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gives a loggable form of a command line or command argument: the password (or key)
 * part of the commands listed below is replaced by {@link #MASK}, the command and the
 * other arguments (user name, group, idents...) are kept.
 * <p>
 * Command names can be changed in the commands configuration, so the commands are
 * identified first by the handler method that runs them ("doSITE_CHPASS"). The table of
 * default command names is only a fallback, used when the handler method is unknown or
 * is not in the method table. To cover a new command add a line to the static block.
 */
public final class LogMasker {

    public static final String MASK = "****";

    private static final Pattern TOKEN = Pattern.compile("\\S+");

    /** Handler method name -> secret part of the argument */
    private static final Map<String, Rule> SECRET_BY_METHOD = new HashMap<>();

    /** Default command name (upper case) -> secret part of the argument */
    private static final Map<String, Rule> SECRET_BY_NAME = new HashMap<>();

    static {
        // PASS <password>
        register(Rule.from(0), "doPASS", "PASS");
        // SITE PASSWD <password>
        register(Rule.from(0), "doSITE_PASSWD", "SITE PASSWD", "PASSWD");
        // SITE CHPASS <user> <password>
        register(Rule.from(1), "doSITE_CHPASS", "SITE CHPASS", "CHPASS");
        // SITE ADDUSER <user> <password> [<ident@ip> ...]
        register(Rule.only(1), "doSITE_ADDUSER", "SITE ADDUSER", "ADDUSER");
        // SITE GADDUSER <group> <user> <password> [<ident@ip> ...]
        register(Rule.only(2), "doSITE_GADDUSER", "SITE GADDUSER", "GADDUSER");
        // sitebot: SITE IDENT / ident <user> <password>
        register(Rule.from(1), "doIdent", "SITE IDENT", "IDENT");
        // sitebot: invite <user> <password> (SITE INVITE over FTP is doSITE_INVITE [<botname>] <nick>, no secret)
        register(Rule.from(1), "doInvite", "INVITE");
        // sitebot: SITE UNIDENT / unident <user> <password>
        register(Rule.from(1), "doUNIdent", "SITE UNIDENT", "UNIDENT");
        // sitebot: SITE SETBLOWFISH / SITE SETKEY [<botname>] <blowkey>
        register(Rule.from(0), "doSITE_SETBLOWFISH", "SITE SETBLOWFISH", "SETBLOWFISH", "SITE SETKEY", "SETKEY");
    }

    private LogMasker() {
    }

    private static void register(Rule rule, String method, String... defaultNames) {
        SECRET_BY_METHOD.put(method, rule);
        for (String name : defaultNames) {
            SECRET_BY_NAME.put(normalize(name), rule);
        }
    }

    private static Rule findRule(String method, String command) {
        Rule rule = method == null ? null : SECRET_BY_METHOD.get(method);
        if (rule == null && command != null) {
            rule = SECRET_BY_NAME.get(normalize(command));
        }
        return rule;
    }

    /**
     * @param method   the name of the handler method that runs the command (e.g. "doSITE_CHPASS"), may be null
     * @param command  the command as dispatched (e.g. "site chpass" or "chpass"), may be null
     * @param argument its argument, may be null
     * @return the argument with its secret part masked, or the argument unchanged
     */
    public static String maskArgument(String method, String command, String argument) {
        if (argument == null) {
            return null;
        }
        Rule rule = findRule(method, command);
        return rule == null ? argument : rule.apply(argument);
    }

    /**
     * Same as {@link #maskArgument(String, String, String)} when only the command name is known.
     */
    public static String maskArgument(String command, String argument) {
        return maskArgument(null, command, argument);
    }

    /**
     * Same as {@link #maskCommandLine(String, Map)} without the commands configuration:
     * only the default command names are recognised.
     */
    public static String maskCommandLine(String commandLine) {
        return maskCommandLine(commandLine, null);
    }

    /**
     * @param commandLine a full command line, e.g. "SITE CHPASS bob secret" or "invite bob secret"
     * @param commands    the commands configuration (lower case command name -> properties with
     *                    the "method" of its handler) used to find the handler method, may be null
     * @return the line with the secret part of the argument masked, or the line unchanged
     */
    public static String maskCommandLine(String commandLine, Map<String, Properties> commands) {
        if (commandLine == null) {
            return null;
        }
        Matcher m = TOKEN.matcher(commandLine);
        if (!m.find()) {
            return commandLine;
        }
        String command = m.group();
        int commandEnd = m.end();
        if (command.equalsIgnoreCase("SITE") && m.find()) {
            command = command + " " + m.group();
            commandEnd = m.end();
        }
        String method = null;
        if (commands != null) {
            Properties p = commands.get(command.toLowerCase(Locale.ROOT));
            if (p != null) {
                method = p.getProperty("method");
            }
        }
        Rule rule = findRule(method, command);
        if (rule == null) {
            return commandLine;
        }
        return commandLine.substring(0, commandEnd) + rule.apply(commandLine.substring(commandEnd));
    }

    private static String normalize(String command) {
        return command.trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
    }

    /**
     * Which whitespace separated tokens of the argument are secret: token {@code index} only,
     * or token {@code index} and everything after it.
     */
    private record Rule(int index, boolean toEnd) {

        static Rule from(int index) {
            return new Rule(index, true);
        }

        static Rule only(int index) {
            return new Rule(index, false);
        }

        String apply(String argument) {
            Matcher m = TOKEN.matcher(argument);
            for (int i = 0; m.find(); i++) {
                if (i == index) {
                    String rest = toEnd ? "" : argument.substring(m.end());
                    return argument.substring(0, m.start()) + MASK + rest;
                }
            }
            return argument;
        }
    }
}
