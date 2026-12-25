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
package org.drftpd.master.sitebot.commands;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.common.extensibility.PluginInterface;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandInterface;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.ImproperUsageException;
import org.drftpd.master.commands.StandardCommandManager;
import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.master.sitebot.ServiceCommand;
import org.drftpd.master.sitebot.SiteBot;
import org.drftpd.master.sitebot.SiteBotWrapper;
import org.drftpd.master.sitebot.UserDetails;
import org.drftpd.master.sitebot.event.InviteEvent;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.UserFileException;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.StringTokenizer;

/**
 * @author djb61
 * @version $Id$
 */
public class UserHandler extends CommandInterface {

    private static final Logger logger = LogManager.getLogger(UserHandler.class);

    // Failed passwords of IDENT, INVITE and UNIDENT, per requester only: failures for an account
    // never stop its owner, who asks from another host, from giving the right password
    private static final PasswordFailureThrottle THROTTLE = new PasswordFailureThrottle();

    static PasswordFailureThrottle getThrottle() {
        return THROTTLE;
    }

    /**
     * @return the key the password failures of the sender of request are counted under, or the
     * ftp user for SITE UNIDENT from ftp. For an IRC sender it is its host, because nick and user
     * are free to change; for an IPv6 address the /64 prefix, the usual smallest allocation to one
     * customer. When the host is unknown (empty, or "null") the key falls back to the full
     * nick!user@host ident, then to the nick, so that such senders do not all share one bucket
     * where one of them could slow down the others. Only a sender without any of these shares
     * the last-resort "irc:unknown" key.
     */
    static String senderKey(CommandRequest request) {
        if (request.getSession() instanceof ServiceCommand) {
            ServiceCommand session = (ServiceCommand) request.getSession();
            String ident = session.getIdent();
            if (ident != null && !ident.isEmpty()) {
                String host = ident.substring(ident.lastIndexOf('@') + 1).trim().toLowerCase(Locale.ROOT);
                if (ident.indexOf('@') >= 0 && !host.isEmpty() && !host.equals("null")) {
                    String prefix = ipv6Prefix64(host);
                    return prefix != null ? "irchost6:" + prefix : "irchost:" + host;
                }
                return "irc:" + ident;
            }
            UserDetails ircUser = session.getIrcUser();
            if (ircUser != null && ircUser.getNick() != null && !ircUser.getNick().isEmpty()) {
                return "ircnick:" + ircUser.getNick();
            }
            return "irc:unknown";
        }
        return request.getUser() == null ? null : "ftp:" + request.getUser();
    }

    /**
     * @return the first 64 bits of host as 16 hex digits if host is an IPv6 address literal,
     * otherwise null. No name lookup is done: only literals made of hex digits, ':' and '.'
     * (an embedded IPv4 tail) are parsed.
     */
    public static String ipv6Prefix64(String host) {
        if (host.indexOf(':') < 0 || !host.matches("[0-9a-fA-F:.]+")) {
            return null;
        }
        byte[] address;
        try {
            // the brackets make it a literal only: an invalid one fails without any name lookup
            address = InetAddress.getByName("[" + host + "]").getAddress();
        } catch (UnknownHostException | RuntimeException e) {
            return null;
        }
        if (address.length != 16) {
            return null;
        }
        StringBuilder sb = new StringBuilder(16);
        for (int i = 0; i < 8; i++) {
            sb.append(String.format("%02x", address[i] & 0xff));
        }
        return sb.toString();
    }

    public CommandResponse doIdent(CommandRequest request) throws ImproperUsageException {
        StringTokenizer st = new StringTokenizer(request.getArgument());
        if (st.countTokens() < 2) {
            throw new ImproperUsageException();
        }

        String username = st.nextToken();
        String password = st.nextToken();

        User user = getUserWithPassword(username, password, senderKey(request));
        if (user != null) {
            ServiceCommand commSession = (ServiceCommand) request.getSession();
            String ident = commSession.getIdent();
            String existIdentString = "";
            try {
                existIdentString = user.getKeyedMap().getObject(UserManagement.IRCIDENT);
            } catch (KeyNotFoundException e) {
                // Means no existing idents at all, safe to proceed
            }
            String[] existIdents = existIdentString.split(",");
            boolean foundOld = false;
            StringBuilder newIdents = new StringBuilder();
            String sourceBot = commSession.getBot().getBotName();
            for (int i = 0; i < existIdents.length; i++) {
                if (existIdents[i].startsWith(sourceBot + "|")) {
                    newIdents.append(sourceBot);
                    newIdents.append("|");
                    newIdents.append(ident);
                    foundOld = true;
                } else {
                    newIdents.append(existIdents[i]);
                }
                if (i < existIdents.length - 1) {
                    newIdents.append(",");
                }
            }
            if (!foundOld) {
                if (newIdents.length() > 0) {
                    newIdents.append(",");
                }
                newIdents.append(sourceBot);
                newIdents.append("|");
                newIdents.append(ident);
            }
            user.getKeyedMap().setObject(UserManagement.IRCIDENT, newIdents.toString());
            user.commit();
            if (commSession.getIrcUser() != null) {
                commSession.getIrcUser().lookUpAgain();
            }
            logger.info("Set IRC ident to '{}' for {} on bot {}", ident, user.getName(), sourceBot);
            request.getSession().printOutput("Set IRC ident to '" + ident + "' for " + user.getName() + " on bot " + sourceBot);
        }
        return null;
    }

    /**
     * @return the user if the password is the user's password, otherwise null
     */
    private static User getUserWithPassword(String username, String password, String sender) {
        User user = getUserOrCountFailure(username, sender);
        return user != null && checkLogin(user, password, sender) ? user : null;
    }

    /**
     * @return the user, or null (counted as a password failure of the sender) if unknown
     */
    private static User getUserOrCountFailure(String username, String sender) {
        try {
            return GlobalContext.getGlobalContext().getUserManager().getUserByName(username);
        } catch (NoSuchUserException e) {
            logger.warn("{} {}", username, e.getMessage(), e);
            THROTTLE.reserve(sender, System.currentTimeMillis());
            return null;
        } catch (UserFileException e) {
            logger.warn("Error loading userfile for {}", username, e);
            return null;
        }
    }

    /**
     * @return true if password is the user's password and the account has not expired, like an ftp login
     * (deleted users are already refused by getUserByName). After too many failures from the sender
     * the password is not checked for a while and this fails the same way. Failures are only counted
     * per sender, so other senders, the owner of the account included, are not slowed down. A success
     * does not clear the failures of the sender, else a sender with an account of its own could clear
     * them between two guesses; they are forgotten after a while without failure.
     */
    private static boolean checkLogin(User user, String password, String sender) {
        long now = System.currentTimeMillis();
        // Refusal check and reservation of this attempt in one step, before the password is checked
        if (!THROTTLE.reserve(sender, now)) {
            logger.info("Not checking the password for {} from {}: too many failures", user.getName(), sender);
            return false;
        }
        if (!user.checkPassword(password)) {
            // the reservation stays counted as the failure
            if (THROTTLE.accountFailure(user.getName(), sender, now)) {
                // Never log the password that was tried
                logger.warn("Bad passwords for user {} from {} or more different IRC/ftp requesters within {} minutes",
                        user.getName(), PasswordFailureThrottle.WARN_REQUESTERS,
                        PasswordFailureThrottle.FORGET_AFTER_MILLIS / 60000L);
            }
            return false;
        }
        THROTTLE.succeeded(sender, now);
        if (UserDetails.isExpired(user)) {
            logger.info("Refusing IRC ident/invite for expired user {}", user.getName());
            return false;
        }
        return true;
    }

    /**
     * From ftp, unsetting the IRC ident of the caller's own account, or of any account when the
     * caller matches the unident.others permission (default =siteop), needs no password
     */
    private boolean mayUnidentWithoutPassword(CommandRequest request, String username) {
        if (request.getUser() == null) {
            return false;
        }
        if (request.getUser().equals(username)) {
            return true;
        }
        return checkCustomPermission(request, "unident.others", "=siteop");
    }

    private static User getUserObjectOrNull(String username) {
        try {
            return GlobalContext.getGlobalContext().getUserManager().getUserByName(username);
        } catch (NoSuchUserException e) {
            return null;
        } catch (UserFileException e) {
            logger.warn("Error loading userfile for {}", username, e);
            return null;
        }
    }

    public CommandResponse doUNIdent(CommandRequest request) throws ImproperUsageException {
        if (!request.hasArgument()) {
            throw new ImproperUsageException();
        }
        StringTokenizer st = new StringTokenizer(request.getArgument());
        String username = st.nextToken();
        String password = st.hasMoreTokens() ? st.nextToken() : null;

        User user;
        if (!(request.getSession() instanceof ServiceCommand) && mayUnidentWithoutPassword(request, username)) {
            // From ftp: the caller's own account, or any account with the unident.others permission
            user = getUserObjectOrNull(username);
            if (user == null) {
                return new CommandResponse(550, "No such user " + username);
            }
        } else {
            if (password == null) {
                throw new ImproperUsageException();
            }
            user = getUserWithPassword(username, password, senderKey(request));
            if (user == null) {
                logger.warn("Not unsetting the IRC ident of {}: unknown user or bad password", username);
                if (!(request.getSession() instanceof ServiceCommand)) {
                    return StandardCommandManager.genericResponse("RESPONSE_530_ACCESS_DENIED");
                }
                return null;
            }
        }

        // Unset for all bots, the command is also available from ftp where there is no bot
        user.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        user.commit();
        SiteBotWrapper wrapper = getSiteBotWrapper();
        if (wrapper != null) {
            for (SiteBot bot : wrapper.getBots()) {
                bot.forgetFtpUser(user.getName());
            }
        }
        logger.info("Unset IRC ident for {}", user.getName());
        if (!(request.getSession() instanceof ServiceCommand)) {
            // ftp needs a final reply
            return new CommandResponse(200, "IRC ident cleared for " + user.getName());
        }
        request.getSession().printOutput("Unset IRC ident for " + user.getName());
        return null;
    }


    public CommandResponse doInvite(CommandRequest request) throws ImproperUsageException {
        StringTokenizer st = new StringTokenizer(request.getArgument());
        if (st.countTokens() < 2) {
            throw new ImproperUsageException();
        }

        String username = st.nextToken();
        String password = st.nextToken();

        User user = getUserOrCountFailure(username, senderKey(request));
        if (user == null) {
            return null;
        }
        ServiceCommand session = (ServiceCommand) request.getSession();
        boolean success = checkLogin(user, password, senderKey(request));
        GlobalContext.getEventService().publish(
                new InviteEvent(success ? "INVITE" : "BINVITE", session.getIrcUser().getNick(),
                        session.getIdent(), user, session.getBot().getBotName()));

        if (success) {
            String ident = session.getIdent();
            String existIdentString = "";
            try {
                existIdentString = user.getKeyedMap().getObject(UserManagement.IRCIDENT);
            } catch (KeyNotFoundException e) {
                // Means no existing idents at all, safe to proceed
            }
            boolean foundOld = false;
            String[] existIdents = existIdentString.split(",");
            StringBuilder newIdents = new StringBuilder();
            String sourceBot = session.getBot().getBotName();
            for (int i = 0; i < existIdents.length; i++) {
                if (existIdents[i].startsWith(sourceBot + "|")) {
                    newIdents.append(sourceBot);
                    newIdents.append("|");
                    newIdents.append(ident);
                    foundOld = true;
                } else {
                    newIdents.append(existIdents[i]);
                }
                if (i < existIdents.length - 1) {
                    newIdents.append(",");
                }
            }
            if (!foundOld) {
                if (newIdents.length() > 0) {
                    newIdents.append(",");
                }
                newIdents.append(sourceBot);
                newIdents.append("|");
                newIdents.append(ident);
            }
            logger.info("Invited \"{}\" as user {}", session.getIdent(), user.getName());
            user.getKeyedMap().setObject(UserManagement.IRCIDENT, newIdents.toString());
            user.commit();
        } else {
            // Never log the argument, it holds the password that was tried
            logger.warn("{} attempted {} for user {} with a bad password or an expired account", session.getIrcUser().getNick(),
                    request.getCommand(), user.getName());
        }
        return null;
    }

    private static SiteBotWrapper getSiteBotWrapper() {
        for (PluginInterface plugin : GlobalContext.getGlobalContext().getPlugins()) {
            if (plugin instanceof SiteBotWrapper) {
                return (SiteBotWrapper) plugin;
            }
        }
        return null;
    }

    public CommandResponse doSITE_INVITE(CommandRequest request) throws ImproperUsageException {
        if (!request.hasArgument()) {
            throw new ImproperUsageException();
        }
        SiteBotWrapper wrapper = getSiteBotWrapper();
        if (wrapper == null) {
            return new CommandResponse(500, "No SiteBots loaded");
        }
        boolean multipleBots = wrapper.getBots().size() > 1;
        StringTokenizer st = new StringTokenizer(request.getArgument());

        String botname;
        if (st.countTokens() >= 2) {
            botname = st.nextToken();
        } else {
            botname = wrapper.getBots().get(0).getBotName();
        }
        String nickname = st.nextToken();
        User user = request.getSession().getUserNull(request.getUser());
        if (user == null) {
            // e.g. from an IRC nick that is not linked to an ftp user
            return StandardCommandManager.genericResponse("RESPONSE_530_ACCESS_DENIED");
        }
        if (multipleBots) {
            logger.info("Inviting {} with nickname {} using bot {}", request.getUser(), nickname, botname);
            GlobalContext.getEventService().publish(
                    new InviteEvent("INVITE", nickname, user, botname));
            return new CommandResponse(200, "Inviting " + nickname + " with bot " + botname);
        }
        logger.info("Inviting {} with nickname {}", request.getUser(), nickname);
        GlobalContext.getEventService().publish(
                new InviteEvent("INVITE", nickname, user, botname));
        return new CommandResponse(200, "Inviting " + nickname);
    }
}
