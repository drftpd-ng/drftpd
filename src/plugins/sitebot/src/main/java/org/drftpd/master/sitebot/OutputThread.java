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
package org.drftpd.master.sitebot;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.util.LogMasker;

import java.io.BufferedWriter;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @author Modified from PircBot by Paul James Mutton, http://www.jibble.org/
 * @author djb61
 * @version $Id$
 */
public class OutputThread extends Thread {

    private static final Logger logger = LogManager.getLogger(OutputThread.class);

    /** First word of a message to a services bot that is followed by a password */
    private static final Set<String> SERVICES_AUTH_VERBS = Set.of(
            "IDENTIFY", "ID", "REGISTER", "GROUP", "GHOST", "RECOVER", "RELEASE", "REGAIN", "AUTH", "LOGIN");

    /** A line of the !blowfish / SITE BLOWFISH reply: "#chan - mode - key" */
    private static final Pattern BLOWFISH_KEY_LINE = Pattern.compile("^(\\S+ - (?i:ecb|cbc) - ).+$");

    private SiteBot _bot = null;
    private Queue _outQueue = null;

    /**
     * Constructs an OutputThread for the underlying SiteBot.  All messages
     * sent to the IRC server are sent by this OutputThread to avoid hammering
     * the server.  Messages are sent immediately if possible.  If there are
     * multiple messages queued, then there is a delay imposed.
     *
     * @param bot      The underlying SiteBot instance.
     * @param outQueue The Queue from which we will obtain our messages.
     */
    OutputThread(SiteBot bot, Queue outQueue) {
        _bot = bot;
        _outQueue = outQueue;
        this.setName(bot.getBotName() + "-OutputThread");
    }

    /**
     * A static method to write a line to a BufferedOutputStream and then pass
     * the line to the log method of the supplied SiteBot instance.
     *
     * @param bot  The underlying SiteBot instance.
     * @param line The line to be written. "\r\n" is appended to the end, CR and LF in it
     *             are replaced by a space and NUL is removed so that it stays one IRC line.
     */
    static void sendRawLine(SiteBot bot, BufferedWriter bwriter, String line) {
        line = toSingleLine(line);
        if (line.length() > bot.getConfig().getMaxLineLength() - 2) {
            line = line.substring(0, bot.getConfig().getMaxLineLength() - 2);
        }
        synchronized (bwriter) {
            try {
                bwriter.write(line + "\r\n");
                bwriter.flush();
                // Never log credentials or keys
                if (logger.isDebugEnabled()) {
                    logger.debug("[RAW OUTPUT]: {}", maskForLog(line));
                }
            } catch (Exception e) {
                logger.debug("We were unable to send message due to some exception", e);
                // Silent response - just lose the line.
            }
        }
    }

    /**
     * Masks the passwords and keys of an outgoing line for logging: server PASS and SASL
     * AUTHENTICATE, OPER, channel keys of JOIN, services commands (identify, register...)
     * and the channel keys listed by the blowfish command.
     */
    static String maskForLog(String line) {
        if (line == null) {
            return null;
        }
        String masked = SaslNegotiator.maskForLog(line);
        if (!masked.equals(line)) {
            return masked;
        }
        String[] parts = line.split(" ", 3);
        if (parts.length == 2 && parts[0].equalsIgnoreCase("IDENTIFY")) {
            // IDENTIFY <password>, an alias for NickServ on some ircds
            return parts[0] + " " + LogMasker.MASK;
        }
        if (parts.length < 3) {
            return line;
        }
        String command = parts[0].toUpperCase(Locale.ROOT);
        switch (command) {
            case "IDENTIFY" -> {
                // IDENTIFY <account> <password>
                return parts[0] + " " + LogMasker.MASK;
            }
            case "JOIN", "OPER" -> {
                // JOIN <channels> <keys>, OPER <name> <password>
                return parts[0] + " " + parts[1] + " " + LogMasker.MASK;
            }
            case "NICKSERV", "NS", "AUTHSERV" -> {
                // NICKSERV IDENTIFY <password> ..., also written NICKSERV :IDENTIFY <password>
                String verb = parts[1].startsWith(":") ? parts[1].substring(1) : parts[1];
                if (SERVICES_AUTH_VERBS.contains(verb.toUpperCase(Locale.ROOT))) {
                    return parts[0] + " " + parts[1] + " " + LogMasker.MASK;
                }
                return line;
            }
            case "PRIVMSG", "NOTICE", "SQUERY" -> {
                String text = parts[2].startsWith(":") ? parts[2].substring(1) : parts[2];
                String prefix = line.substring(0, line.length() - text.length());
                if (isServices(parts[1])) {
                    String[] words = text.split(" ", 2);
                    if (words.length == 2 && SERVICES_AUTH_VERBS.contains(words[0].toUpperCase(Locale.ROOT))) {
                        return prefix + words[0] + " " + LogMasker.MASK;
                    }
                    return line;
                }
                Matcher m = BLOWFISH_KEY_LINE.matcher(text);
                if (m.matches()) {
                    return prefix + m.group(1) + LogMasker.MASK;
                }
                return line;
            }
            default -> {
                return line;
            }
        }
    }

    private static boolean isServices(String target) {
        int at = target.indexOf('@');
        String nick = (at >= 0 ? target.substring(0, at) : target).toLowerCase(Locale.ROOT);
        return nick.endsWith("serv") || nick.equals("q") || nick.equals("x");
    }

    /**
     * Returns line with CR and LF replaced by a space and NUL removed
     */
    static String toSingleLine(String line) {
        return line.replace('\r', ' ').replace('\n', ' ').replace("\0", "");
    }

    /**
     * This method starts the Thread consuming from the outgoing message
     * Queue and sending lines to the server.
     */
    public void run() {
        try {
            boolean running = true;
            while (running) {
                if (_bot.getMessageDelay() > 0) {
                    // Small delay to prevent spamming of the channel
                    Thread.sleep(_bot.getMessageDelay());
                }

                String line = _outQueue.next();
                if (line != null) {
                    _bot.sendRawLine(line);
                } else {
                    logger.debug("Got null line");
                    running = false;
                }
            }
        } catch (InterruptedException e) {
            // Just let the method return naturally...
        }
    }
}
