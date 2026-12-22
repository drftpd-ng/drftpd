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
package org.drftpd.master.commands.login;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandInterface;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.ImproperUsageException;
import org.drftpd.master.commands.StandardCommandManager;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.slavemanagement.SlaveCertificatePin;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.UserFileException;

import java.util.Locale;
import java.util.Map;

/**
 * SITE CERT: the TLS client certificates of the own account. Siteops manage other accounts with
 * SITE CHANGE &lt;user&gt; cert add|del &lt;fingerprint&gt;.
 */
public class CertificateHandler extends CommandInterface {

    private static final Logger logger = LogManager.getLogger(CertificateHandler.class);

    /** Permission in the command configuration: who may run SITE CERT ADD */
    static final String SELF_ADD = "selfadd";

    /**
     * USAGE: site cert | site cert add | site cert del &lt;fingerprint&gt; | site cert list [user]
     */
    public CommandResponse doSITE_CERT(CommandRequest request) throws ImproperUsageException {
        User user = request.getSession().getUserNull(request.getUser());
        if (user == null) {
            return StandardCommandManager.genericResponse("RESPONSE_530_ACCESS_DENIED");
        }
        String[] args = request.hasArgument() ? request.getArgument().trim().split("\\s+", 2) : new String[]{""};
        String rest = args.length > 1 ? args[1].trim() : "";
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "" -> {
                return show(request, user);
            }
            case "add" -> {
                if (!rest.isEmpty()) {
                    throw new ImproperUsageException();
                }
                return add(request, user);
            }
            case "del" -> {
                if (rest.isEmpty()) {
                    throw new ImproperUsageException();
                }
                return del(user, rest);
            }
            case "list" -> {
                return list(user, rest);
            }
            default -> throw new ImproperUsageException();
        }
    }

    private static String presented(CommandRequest request) {
        return request.getSession().getObject(BaseFtpConnection.CLIENTCERT, null);
    }

    private CommandResponse show(CommandRequest request, User user) {
        String fingerprint = presented(request);
        if (fingerprint == null) {
            return new CommandResponse(200, "No client certificate on this connection");
        }
        CommandResponse response = new CommandResponse(200, ClientCertificate.isOnAccount(user, fingerprint)
                ? "This certificate is on your account" : "This certificate is not on your account");
        response.addComment(fingerprint);
        return response;
    }

    private CommandResponse add(CommandRequest request, User user) {
        if (!checkCustomPermission(request, SELF_ADD, "=siteop")) {
            return StandardCommandManager.genericResponse("RESPONSE_530_ACCESS_DENIED");
        }
        String fingerprint = presented(request);
        if (fingerprint == null) {
            return new CommandResponse(550, "No client certificate on this connection");
        }
        // If the bouncer ends the TLS connection the certificate is the bouncer's, the same for all its users
        if (request.getSession().getObject(BaseFtpConnection.BOUNCERALLOWED, false)) {
            return new CommandResponse(550, "Not possible through a bouncer, ask a siteop to add your certificate");
        }
        try {
            if (!ClientCertificate.add(user, fingerprint)) {
                return new CommandResponse(200, "This certificate is already on your account");
            }
        } catch (IllegalStateException e) {
            return new CommandResponse(550, e.getMessage());
        }
        user.commit();
        logger.info("'{}' added the certificate {} to their account", user.getName(), fingerprint);
        CommandResponse response = new CommandResponse(200, "Certificate added to your account");
        response.addComment(fingerprint);
        return response;
    }

    private CommandResponse del(User user, String argument) {
        String fingerprint = SlaveCertificatePin.canonical(argument);
        if (fingerprint == null) {
            return new CommandResponse(501, "Not a SHA-256 fingerprint (64 hex digits)");
        }
        if (!ClientCertificate.remove(user, fingerprint)) {
            return new CommandResponse(550, "This certificate is not on your account");
        }
        user.commit();
        logger.info("'{}' removed the certificate {} from their account", user.getName(), fingerprint);
        return new CommandResponse(200, "Certificate removed from your account");
    }

    private CommandResponse list(User user, String username) {
        User target = user;
        if (!username.isEmpty() && !username.equals(user.getName())) {
            if (!user.isAdmin()) {
                return StandardCommandManager.genericResponse("RESPONSE_530_ACCESS_DENIED");
            }
            try {
                target = GlobalContext.getGlobalContext().getUserManager().getUserByName(username);
            } catch (NoSuchUserException e) {
                return new CommandResponse(550, "User " + username + " not found");
            } catch (UserFileException e) {
                logger.error("Error loading user {}", username, e);
                return new CommandResponse(550, "Error loading user: " + e.getMessage());
            }
        }
        Map<String, String> certs = ClientCertificate.list(target);
        CommandResponse response = new CommandResponse(200, certs.size() + " certificate(s) on the account of "
                + target.getName());
        certs.forEach((fingerprint, date) -> response.addComment(fingerprint + (date.isEmpty() ? "" : " added " + date)));
        return response;
    }
}
