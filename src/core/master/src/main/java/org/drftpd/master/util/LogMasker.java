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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gives a loggable form of a command line or command argument: the password (or key)
 * part of the commands listed below is replaced by {@link #MASK}, the command and the
 * other arguments (user name, group, idents...) are kept.
 * <p>
 * Command names are matched case-insensitively. FTP commands are registered with their
 * full name ("PASS", "SITE PASSWD"); sitebot (IRC) commands with their name without the
 * trigger ("passwd", "invite"). To cover a new command add a line to the static block.
 */
public final class LogMasker {

    public static final String MASK = "****";

    private static final Pattern TOKEN = Pattern.compile("\\S+");

    private static final Map<String, Rule> SECRET_ARGUMENTS = new HashMap<>();

    static {
        // PASS <password>
        register(Rule.from(0), "PASS");
        // SITE PASSWD <password>
        register(Rule.from(0), "SITE PASSWD", "PASSWD");
        // SITE CHPASS <user> <password>
        register(Rule.from(1), "SITE CHPASS", "CHPASS");
        // SITE ADDUSER <user> <password> [<ident@ip> ...]
        register(Rule.only(1), "SITE ADDUSER", "ADDUSER");
        // SITE GADDUSER <group> <user> <password> [<ident@ip> ...]
        register(Rule.only(2), "SITE GADDUSER", "GADDUSER");
        // sitebot: SITE IDENT / ident / invite / SITE UNIDENT / unident <user> <password>
        // (SITE INVITE over FTP takes [<botname>] <nick> and is left alone)
        register(Rule.from(1), "SITE IDENT", "IDENT", "INVITE", "SITE UNIDENT", "UNIDENT");
        // sitebot: SITE SETBLOWFISH / SITE SETKEY [<botname>] <blowkey>
        register(Rule.from(0), "SITE SETBLOWFISH", "SETBLOWFISH", "SITE SETKEY", "SETKEY");
    }

    private LogMasker() {
    }

    private static void register(Rule rule, String... commands) {
        for (String command : commands) {
            SECRET_ARGUMENTS.put(command.toUpperCase(Locale.ROOT), rule);
        }
    }

    /**
     * @param command  the command as dispatched, e.g. "PASS", "SITE CHPASS" or "chpass"
     * @param argument its argument, may be null
     * @return the argument with its secret part masked, or the argument unchanged
     */
    public static String maskArgument(String command, String argument) {
        if (command == null || argument == null) {
            return argument;
        }
        Rule rule = SECRET_ARGUMENTS.get(normalize(command));
        return rule == null ? argument : rule.apply(argument);
    }

    /**
     * @param commandLine a full command line, e.g. "SITE CHPASS bob secret" or "invite bob secret"
     * @return the line with the secret part of the argument masked, or the line unchanged
     */
    public static String maskCommandLine(String commandLine) {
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
        Rule rule = SECRET_ARGUMENTS.get(normalize(command));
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
