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
package org.drftpd.master.commands.login;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.io.PermissionDeniedException;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandInterface;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.StandardCommandManager;
import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.master.event.UserEvent;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.ClientName;
import org.drftpd.master.network.FtpReply;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.UserFileException;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.ObjectNotValidException;
import org.drftpd.slave.exceptions.FileExistsException;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ResourceBundle;
import java.util.regex.PatternSyntaxException;

/**
 * @author mog
 * @author djb61
 * @version $Id$
 */
public class LoginHandler extends CommandInterface {
    private static final Logger logger = LogManager.getLogger(LoginHandler.class);

    /**
     * Prefix in front of the user name in {@code USER} asking to kill the ghost
     * connections of that user once logged in.
     */
    public static final char KILL_GHOSTS_PREFIX = '!';

    private ResourceBundle _bundle;

    /**
     * @return true if the {@code USER} argument starts with the kill-ghosts prefix
     */
    public static boolean hasKillGhostsPrefix(String argument) {
        return argument != null && !argument.isEmpty() && argument.charAt(0) == KILL_GHOSTS_PREFIX;
    }

    /**
     * Returns the user name a {@code USER} argument logs in as, that is the argument
     * without a single leading kill-ghosts prefix. Every check made on the {@code USER}
     * argument (pre hooks included) must use this name, not the raw argument.
     */
    public static String getLoginUsername(String argument) {
        return hasKillGhostsPrefix(argument) ? argument.substring(1) : argument;
    }

    public void initialize(String method, String pluginName, StandardCommandManager cManager) {
        super.initialize(method, pluginName, cManager);
        _bundle = cManager.getResourceBundle();
    }

    /**
     * Syntax: IDNT ident@ip:dns<br>
     * An IPv6 address can be in brackets, ident@[ip]:dns, or not. Without a host name a bouncer sends the address
     * again in place of dns.<br>
     * Returns nothing on success.
     */
    public CommandResponse doIDNT(CommandRequest request) {
        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
        request.getSession().setObject(BaseFtpConnection.FAILEDLOGIN, true);

        if (request.getSession().getObject(BaseFtpConnection.ADDRESS, null) != null) {
            logger.error("Multiple IDNT commands");
            request.getSession().setObject(BaseFtpConnection.FAILEDREASON, "IDNT Multiple");
            return new CommandResponse(530, "Multiple IDNT commands");
        }

        if (!conn.getObject(BaseFtpConnection.BOUNCERALLOWED, false)) {
            logger.warn("IDNT from non-bnc");
            request.getSession().setObject(BaseFtpConnection.FAILEDREASON, "IDNT Non-BNC");
            return StandardCommandManager.genericResponse("RESPONSE_530_ACCESS_DENIED");
        }

        String arg = request.hasArgument() ? request.getArgument() : "";
        int pos1 = arg.indexOf('@');

        if (pos1 == -1) {
            request.getSession().setObject(BaseFtpConnection.FAILEDREASON, "IDNT Syntax");
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        String address = idntAddress(arg.substring(pos1 + 1));

        if (address == null) {
            request.getSession().setObject(BaseFtpConnection.FAILEDREASON, "IDNT Syntax");
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        try {
            request.getSession().setObject(BaseFtpConnection.ADDRESS, InetAddress.getByName(address));
            request.getSession().setObject(BaseFtpConnection.IDENT, arg.substring(0, pos1));
        } catch (UnknownHostException e) {
            logger.info("Invalid hostname passed to IDNT", e);
            request.getSession().setObject(BaseFtpConnection.FAILEDREASON, "IDNT Failed");
            //this will most likely cause control connection to become unsynchronized
            //but give error anyway, this error is unlikely to happen
            return new CommandResponse(501, "IDNT FAILED: " + e.getMessage());
        }

        // bnc doesn't expect any reply
        request.getSession().setObject(BaseFtpConnection.FAILEDLOGIN, false);
        return null;
    }

    /**
     * The address in the "ip:dns" part of an IDNT command. An IPv6 address has colons of its own, so the first colon
     * only ends an IPv4 address or a host name.
     *
     * @return the address, or null if there is none
     */
    static String idntAddress(String ipAndDns) {
        if (ipAndDns.startsWith("[")) {
            int end = ipAndDns.indexOf("]:");
            return end > 0 && isIPv6(ipAndDns.substring(1, end)) ? ipAndDns.substring(1, end) : null;
        }
        // the address twice, when the bouncer has no host name
        int half = ipAndDns.length() / 2;
        if (ipAndDns.length() % 2 == 1 && ipAndDns.charAt(half) == ':'
                && ipAndDns.substring(0, half).equals(ipAndDns.substring(half + 1)) && isIPv6(ipAndDns.substring(0, half))) {
            return ipAndDns.substring(0, half);
        }
        int last = ipAndDns.lastIndexOf(':');
        if (last > 0 && isIPv6(ipAndDns.substring(0, last))) {
            return ipAndDns.substring(0, last);
        }
        int first = ipAndDns.indexOf(':');
        if (first <= 0) {
            return null;
        }
        String address = ipAndDns.substring(0, first);
        // the start of an IPv6 address that could not be read: "2001" alone would be taken as 0.0.7.209
        return first != last && address.matches("[0-9a-fA-F]{1,4}") ? null : address;
    }

    private static boolean isIPv6(String address) {
        if (address.indexOf(':') == -1 || address.startsWith("[")) {
            return false;
        }
        try {
            Inet6Address.ofLiteral(address);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * <code>PASS &lt;SP&gt; <password> &lt;CRLF&gt;</code><br>
     * <p>
     * The argument field is a Telnet string specifying the user's
     * password.  This command must be immediately preceded by the
     * user name command.
     */
    public CommandResponse doPASS(CommandRequest request) {
        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
        request.getSession().setObject(BaseFtpConnection.FAILEDLOGIN, true);

        if (conn.getUserNullUnchecked() == null) {
            request.getSession().setObject(BaseFtpConnection.FAILEDREASON, "PASS Bad-Sequence");
            return StandardCommandManager.genericResponse("RESPONSE_503_BAD_SEQUENCE_OF_COMMANDS");
        }

        // Already logged in: nothing to check, and no reason to close the connection
        if (conn.isAuthenticated()) {
            conn.setObject(BaseFtpConnection.FAILEDLOGIN, false);
            if (!conn.getObject(BaseFtpConnection.CERTLOGIN, false)) {
                return StandardCommandManager.genericResponse("RESPONSE_503_BAD_SEQUENCE_OF_COMMANDS");
            }
            // USER answered 232, but some clients send PASS anyway
            return new CommandResponse(230, conn.jprintf(_bundle, "pass.success", conn.getUsername()));
        }

        // set user password and login
        String pass = request.hasArgument() ? request.getArgument() : "";

        // The certificate may have been taken off the account since USER
        CommandResponse refused = checkCertificateRequired(conn, conn.getUserNullUnchecked());
        if (refused != null) {
            return refused;
        }

        // login failure - close connection
        if (conn.getUserNullUnchecked().checkPassword(pass)) {
            String fingerprint = conn.getObject(BaseFtpConnection.CLIENTCERT, null);
            boolean certificate = ClientCertificate.isOnAccount(conn.getUserNullUnchecked(), fingerprint);
            logger.info("'{}' logged in with {}", conn.getUserNullUnchecked().getName(),
                    certificate ? "password and certificate " + fingerprint : "password");
            return completeLogin(conn, request, 230);
        }

        request.getSession().setObject(BaseFtpConnection.FAILEDREASON, "PASS Failed");
        return new CommandResponse(530, conn.jprintf(_bundle, "pass.fail", request.getUser() == null ? request.getSession().getObject(BaseFtpConnection.FAILEDUSERNAME, "") : request.getUser()));
    }

    /**
     * Logs the user of the connection in, once the password or the certificate has been checked.
     *
     * @param code 230, or 232 when no password is needed (RFC 2228)
     */
    private CommandResponse completeLogin(BaseFtpConnection conn, CommandRequest request, int code) {
        FtpReply refused = GlobalContext.getConnectionManager().completeLogin(conn, conn.getUserNullUnchecked());
        if (refused != null) {
            conn.setObject(BaseFtpConnection.FAILEDREASON, "PASS Max-Logins");
            return new CommandResponse(refused.getCode(), refused.getMessage());
        }
        ClientName.loggedIn(conn);
        GlobalContext.getEventService().publishAsync(new UserEvent(conn.getUserNull(), "LOGIN", System.currentTimeMillis()));

        CommandResponse response = new CommandResponse(code, conn.jprintf(_bundle, "pass.success", conn.getUsername()));

        try {
            response.addComment(ConfigLoader.loadTextFile("welcome.txt"));
        } catch (IOException e) {
            // Not mandatory to have a welcome text, so if it is not present only show a message in debug mode
            logger.debug("No welcome.txt found, silently ignoring this");
        }
        request.getSession().setObject(BaseFtpConnection.FAILEDUSERNAME, "");
        request.getSession().setObject(BaseFtpConnection.FAILEDLOGIN, false);

        // Land the user in its home directory if one is configured
        DirectoryHandle homeDir = getHomeDirectory(conn.getUserNull());
        if (homeDir != null) {
            response.setCurrentDirectory(homeDir);
        }

        // Handle killing of ghosts
        if (request.getSession().getObject(BaseFtpConnection.KILLGHOSTS, false)) {
            for (BaseFtpConnection conn2 : GlobalContext.getConnectionManager().getConnections()) {
                try {
                    // Do not kill this connection
                    if (!conn.equals(conn2)) {
                        if (conn2.getUser().equals(conn.getUser())) {
                            if ((System.currentTimeMillis() - conn2.getLastActive()) > (30 * 1000)) {
                                conn2.stop("Killed on self request by using '!' prefix");
                            }
                        }
                    }
                } catch (NoSuchUserException e) {
                    // The user might have logged of or be deleted, so ignore
                }
            }
        }
        return response;
    }

    /**
     * @return the reply refusing the user, or null unless the user matches usercertrequired and the
     * certificate of this connection is missing or not on the account
     */
    private CommandResponse checkCertificateRequired(BaseFtpConnection conn, User user) {
        String fingerprint = conn.getObject(BaseFtpConnection.CLIENTCERT, null);
        ClientCertificate.Decision decision = ClientCertificate.decide(
                GlobalContext.getConfig().checkPermission(ClientCertificate.PERM_REQUIRED, user), false,
                fingerprint, ClientCertificate.isOnAccount(user, fingerprint));
        switch (decision) {
            case MISSING -> {
                conn.setObject(BaseFtpConnection.FAILEDREASON, "CERT Missing");
                if (GlobalContext.getGlobalContext().getClientAuthMode() == ClientCertificate.Mode.NONE) {
                    logger.warn("'{}' matches {} in perms.conf but clients are not asked for a certificate: set "
                            + "{}=want in master.conf and restart", user.getName(), ClientCertificate.PERM_REQUIRED,
                            ClientCertificate.CLIENT_AUTH_KEY);
                } else {
                    logger.warn("'{}' refused: no client certificate", user.getName());
                }
                return new CommandResponse(530, "Client certificate required");
            }
            case MISMATCH -> {
                conn.setObject(BaseFtpConnection.FAILEDREASON, "CERT Mismatch");
                logger.warn("'{}' refused: the client certificate {} is not on the account", user.getName(), fingerprint);
                return new CommandResponse(530, "Client certificate required");
            }
            default -> {
                return null;
            }
        }
    }

    /**
     * Resolves the home directory of the given user, the per-user override set with
     * {@code SITE CHANGE <user> homedir} takes precedence over 'homedir' in master.conf.
     * The directory is looked up as the user (privpath applies) and is only created when
     * 'homedir.create' is enabled, its parent already exists and the user has the 'makedir'
     * permission for it, in which case it is created with the same permission and privpath
     * checks as MKD. No MKD event is published and no MKD command hooks run.
     *
     * @return the home directory, or null to keep the default (root) directory
     */
    private DirectoryHandle getHomeDirectory(User user) {
        if (user == null) {
            return null;
        }
        String template = user.getKeyedMap().getObject(UserManagement.HOMEDIR, "");
        if (template.isBlank()) {
            template = GlobalContext.getConfig().getMainProperties().getProperty(HomeDirectory.CONF_HOMEDIR, "");
        }
        if (template.isBlank()) {
            return null;
        }
        String group = user.getGroup() == null ? null : user.getGroup().getName();
        String path = HomeDirectory.resolve(template, user.getName(), group);
        if (path == null) {
            logger.warn("Ignoring invalid home directory '{}' for user '{}'", template, user.getName());
            return null;
        }
        boolean create = GlobalContext.getConfig().getMainProperties().getProperty(HomeDirectory.CONF_CREATE, "false").equalsIgnoreCase("true");
        DirectoryHandle root = new DirectoryHandle("/");
        return HomeDirectory.locate(path, create, user.getName(), new HomeDirectory.Access<>() {
            @Override
            public DirectoryHandle lookup(String dirPath) throws FileNotFoundException, ObjectNotValidException {
                return root.getDirectory(dirPath, user);
            }

            @Override
            public boolean exists(String dirPath) {
                return new DirectoryHandle(dirPath).exists();
            }

            @Override
            public boolean canMakeDir(String dirPath) {
                // Same permission check as DirectoryHandle.createDirectory, used by MKD
                return GlobalContext.getConfig().getVFSPermissions().checkPathPermission("makedir", user, new DirectoryHandle(dirPath));
            }

            @Override
            public void create(String dirPath) throws FileExistsException, FileNotFoundException,
                    ObjectNotValidException, PermissionDeniedException {
                int idx = dirPath.lastIndexOf('/');
                String parentPath = idx == 0 ? "/" : dirPath.substring(0, idx);
                DirectoryHandle parent = root.getDirectory(parentPath, user);
                // Same permission and privpath checks as MKD, nothing more: no MKD event
                // (announce, latest dir, nfo/sfv missing) and no MKD command hooks, this is
                // a server action at login and not an upload by the user.
                parent.createDirectory(user, dirPath.substring(idx + 1));
            }
        });
    }

    /**
     * {@code QUIT <CRLF>}<br>
     * <p>
     * This command terminates a USER and if file transfer is not
     * in progress, the server closes the control connection.
     */
    public CommandResponse doQUIT(CommandRequest request) {
        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
        conn.stop();

        return new CommandResponse(221, conn.jprintf(_bundle, "quit.success", request.getUser()));
    }

    private void getIP(CommandRequest request) {
        if (request.getSession().getObject(BaseFtpConnection.ADDRESS, null) == null) {
            request.getSession().setObject(BaseFtpConnection.ADDRESS, ((BaseFtpConnection) request.getSession()).getClientAddress());
        }
    }

    /**
     * {@code USER <SP> <username> <CRLF>}<br>
     * <p>
     * The argument field is a Telnet string identifying the user.
     * The user identification is that which is required by the
     * server for access to its file system.  This command will
     * normally be the first command transmitted by the user after
     * the control connections are made.
     */
    public CommandResponse doUSER(CommandRequest request) {
        BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
        request.getSession().setObject(BaseFtpConnection.FAILEDLOGIN, true);
        conn.setAuthenticated(false);
        conn.setUser(null);
        conn.setObject(BaseFtpConnection.CERTLOGIN, false);

        // argument check
        if (!request.hasArgument()) {
            request.getSession().setObject(BaseFtpConnection.FAILEDREASON, "USER Syntax");
            getIP(request);
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        // Handle killghosts part (the ! in front of the user)
        String username = getLoginUsername(request.getArgument());
        if (hasKillGhostsPrefix(request.getArgument())) {
            request.getSession().setObject(BaseFtpConnection.KILLGHOSTS, true);
        }
        request.getSession().setObject(BaseFtpConnection.FAILEDUSERNAME, username);

        User newUser;

        try {
            newUser = conn.getGlobalContext().getUserManager().getUserByNameIncludeDeleted(username);
        } catch (NoSuchUserException ex) {
            getIP(request);
            request.getSession().setObject(BaseFtpConnection.FAILEDREASON, "USER Non-Existant");
            return new CommandResponse(530, ex.getMessage());
        } catch (UserFileException ex) {
            logger.warn(ex, ex);
            getIP(request);
            request.getSession().setObject(BaseFtpConnection.FAILEDREASON, "USER Non-Existant");
            return new CommandResponse(530, "IOException: " + ex.getMessage());
        } catch (RuntimeException ex) {
            logger.error(ex, ex);
            getIP(request);
            request.getSession().setObject(BaseFtpConnection.FAILEDREASON, "USER Runtime");
            return new CommandResponse(530, "RuntimeException: " + ex.getMessage());
        }

        if (newUser.isDeleted()) {
            getIP(request);
            request.getSession().setObject(BaseFtpConnection.FAILEDREASON, "USER Deleted");
            return new CommandResponse(530, newUser.getKeyedMap().getObject(UserManagement.REASON, StandardCommandManager.genericResponse("RESPONSE_530_ACCESS_DENIED").getMessage()));
        }

        if (!GlobalContext.getConfig().isLoginAllowed(newUser)) {
            getIP(request);
            request.getSession().setObject(BaseFtpConnection.FAILEDREASON, "USER Not-Allowed");
            if (GlobalContext.getConfig().getAllowConnectionsDenyReason() != null) {
                return new CommandResponse(530, GlobalContext.getConfig().getAllowConnectionsDenyReason());
            }
            return StandardCommandManager.genericResponse("RESPONSE_530_ACCESS_DENIED");
        }

        try {
            InetAddress address = request.getSession().getObject(BaseFtpConnection.ADDRESS, null);
            String ident = request.getSession().getObject(BaseFtpConnection.IDENT, null);
            if (ident == null) {
                logger.error("Somehow we got here with an empty IDENT, this should not be possible");
                return new CommandResponse(530, "Internal server error");
            }

            boolean hostMaskPassed;
            if (address != null) {
                // this means that the user is connecting from a BNC.
                hostMaskPassed = newUser.getHostMaskCollection().check(ident, address);
            } else {
                // this mean that the user is connecting to the ftp directly.
                hostMaskPassed = newUser.getHostMaskCollection().check(ident, conn.getClientAddress());

                // ADDRESS is null, let's set it.
                request.getSession().setObject(BaseFtpConnection.ADDRESS, conn.getClientAddress());
            }

            if (hostMaskPassed) {
                //success
                // max_users and num_logins restriction
                FtpReply ftpResponse = GlobalContext.getConnectionManager().canLogin(conn, newUser);

                if (ftpResponse != null) {
                    return new CommandResponse(ftpResponse.getCode(), ftpResponse.getMessage());
                }

                CommandResponse refused = checkCertificateRequired(conn, newUser);
                if (refused != null) {
                    return refused;
                }
                String fingerprint = conn.getObject(BaseFtpConnection.CLIENTCERT, null);
                if (ClientCertificate.decide(false, GlobalContext.getConfig().checkPermission(ClientCertificate.PERM_LOGIN, newUser),
                        fingerprint, ClientCertificate.isOnAccount(newUser, fingerprint)) == ClientCertificate.Decision.LOGIN) {
                    logger.info("'{}' logged in with certificate {}", newUser.getName(), fingerprint);
                    conn.setUser(newUser.getName());
                    conn.setObject(BaseFtpConnection.CERTLOGIN, true);
                    return completeLogin(conn, request, 232);
                }

                request.getSession().setObject(BaseFtpConnection.FAILEDLOGIN, false);
                return new CommandResponse(331, conn.jprintf(_bundle, "user.success", newUser.getName()), request.getCurrentDirectory(), newUser.getName());
            }
        } catch (PatternSyntaxException e) {
            return new CommandResponse(530, e.getMessage());
        }

        request.getSession().setObject(BaseFtpConnection.FAILEDREASON, "USER IP-Failed");
        //fail
        logger.warn("{} failed hostmask check", newUser.getName());
        return StandardCommandManager.genericResponse("RESPONSE_530_ACCESS_DENIED");
    }
}
