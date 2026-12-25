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
import org.drftpd.common.dynamicdata.Key;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.master.commands.usermanagement.expireduser.metadata.ExpiredUserData;
import org.drftpd.master.usermanager.AbstractUserManager;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.UserFileException;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * @author djb61
 * @version $Id$
 */
public class UserDetails {

    public static final Key<String> BLOWKEY = new Key<>(UserDetails.class, "blowfishkey");
    private static final Logger logger = LogManager.getLogger(UserDetails.class);
    private final SiteBot _bot;

    private BlowfishManager _cipher = null;

    private String _blowKey = null;

    private String _blowMode = null;

    private volatile String _ftpUser = null;

    // The ident _ftpUser was found with (the nick part does not follow nick changes)
    private volatile String _linkedIdent = null;

    // nick!user@host this entry was created for, see SiteBot.getUserDetails()
    private volatile String _ident;

    private volatile String _nick;

    private volatile OutputWriter _writer;

    // Last time the bot looked this entry up for the nick, used to expire unused entries
    private volatile long _lastSeen = System.currentTimeMillis();

    // How long an ident without an ftp user is not searched again by SiteBot.isLinkedUser()
    static final long LOOKUP_INTERVAL_MILLIS = 60_000L;

    // Time (RateLimiter.monotonicMillis()) of the next such search
    private volatile long _nextLookup = Long.MIN_VALUE;

    private final ArrayList<ServiceCommand> _commandSessions = new ArrayList<>();

    public UserDetails(String nick, String ident, SiteBot bot) {
        _bot = bot;
        _ident = ident;
        _nick = nick;
        _writer = new OutputWriter(_bot, _nick, null);
        getDetailsFromDB();
    }

    /**
     * @return the nick!user@host this entry belongs to
     */
    protected String getIdent() {
        return _ident;
    }

    /**
     * @return true if this entry was created for exactly this nick!user@host
     */
    protected boolean isIdent(String ident) {
        return ident != null && ident.equals(_ident);
    }

    protected long getLastSeen() {
        return _lastSeen;
    }

    protected void setLastSeen(long lastSeen) {
        _lastSeen = lastSeen;
    }

    protected String getFtpUser() {
        // If we don't know the ftp username then check again as they may have updated the
        // ident in the userfile since we last tried.
        if (_ftpUser == null) {
            getDetailsFromDB();
        }
        String ftpUser = _ftpUser;
        if (ftpUser == null) {
            return null;
        }
        User user = loadUser(ftpUser);
        if (user != null && !isLinked(user)) {
            // The link was removed or replaced since (IDENT, UNIDENT, SITE CHANGE...), look again
            logger.debug("{} is no longer the IRC ident of {} on bot {}", _linkedIdent, ftpUser, _bot.getBotName());
            _ftpUser = null;
            _linkedIdent = null;
            getDetailsFromDB();
            ftpUser = _ftpUser;
            if (ftpUser == null) {
                return null;
            }
            user = loadUser(ftpUser);
        }
        // Commands of a deleted or expired account run as if the nick was not linked,
        // the link is kept so it works again if the account is reactivated
        if (user == null || isExpired(user)) {
            logger.debug("Not running IRC command from {} as {}: the account is deleted or expired", _ident, ftpUser);
            return null;
        }
        return ftpUser;
    }

    /**
     * @return the user, null if deleted or unknown
     */
    private static User loadUser(String ftpUser) {
        try {
            // getUserByName refuses deleted users
            return GlobalContext.getGlobalContext().getUserManager().getUserByName(ftpUser);
        } catch (NoSuchUserException e) {
            return null;
        } catch (UserFileException e) {
            logger.warn("Error loading userfile for {}", ftpUser, e);
            return null;
        }
    }

    /**
     * @return true if the user's IRC idents still hold the ident we found the user with
     */
    private boolean isLinked(User user) {
        return AbstractUserManager.identListContains(user.getKeyedMap().getObjectString(UserManagement.IRCIDENT),
                _bot.getBotName(), _linkedIdent);
    }

    /**
     * @return true if the account has expired, same check and default as the ftp login
     * (ExpiredUserPreHook)
     */
    public static boolean isExpired(User user) {
        return user.getKeyedMap().getObject(ExpiredUserData.EXPIRES, new Date(4102441199000L)).before(new Date());
    }

    /**
     * @return the ftp user if already known, without looking it up
     */
    protected String getKnownFtpUser() {
        return _ftpUser;
    }

    /**
     * @return true if the last search for the ftp user of this ident is a while ago
     */
    boolean isLookupDue() {
        return RateLimiter.monotonicMillis() >= _nextLookup;
    }

    void setLookedUp() {
        _nextLookup = RateLimiter.monotonicMillis() + LOOKUP_INTERVAL_MILLIS;
    }

    /**
     * To be called when this ident was linked to an ftp user, so that it counts from now on
     */
    public void lookUpAgain() {
        _nextLookup = Long.MIN_VALUE;
    }

    protected BlowfishManager getBlowCipher() {
        // If we don't have a cipher for this user then check again as they may have set
        // one on site since we last checked.
        if (_cipher == null) {
            getDetailsFromDB();
        }
        return _cipher;
    }

    protected void setBlowCipher(String blowKey, String blowMode) {
        _cipher = new BlowfishManager(blowKey, blowMode, _bot.getConfig().getBlowfishEcbFallback());
        _blowKey = blowKey;
        _blowMode = blowMode;
        // If we don't know who the user is then try to find them first
        if (_ftpUser == null) {
            getDetailsFromDB();
        }
        // If we know who the user is then update their userfile with the new key
        if (_ftpUser != null) {
            try {
                User user = GlobalContext.getGlobalContext().getUserManager().getUserByName(_ftpUser);
                setUserBlowKey(user);
            } catch (NoSuchUserException e) {
                // do nothing
            } catch (UserFileException e) {
                logger.warn("Error loading userfile for {}", _ftpUser, e);
            }
        }
        // Update cipher in the users OutputWriter
        _writer.updateCipher(_cipher);
    }

    private void getDetailsFromDB() {
        try {
            User user;
            // Check if we need to identify the user by ident or if we know their username
            if (_ftpUser == null) {
                setLookedUp();
                user = GlobalContext.getGlobalContext().getUserManager().getUserByIdent(_ident, _bot.getBotName());
                _ftpUser = user.getName();
                _linkedIdent = _ident;
                // Force any known blowkey to be flushed into user database
                if (_blowKey != null) {
                    setUserBlowKey(user);
                }
            } else {
                user = GlobalContext.getGlobalContext().getUserManager().getUserByName(_ftpUser);
            }
            // If we know of a blowfish key for this user then set this in their userfile
            // now we have identified them, if we don't and they have a key set in the
            // userfile then use that key, if we still can't find a key then try DH1080 if
            // appropriate.
            if (_blowKey != null) {
                setUserBlowKey(user);
            } else {
                try {
                    String userKeysString = user.getKeyedMap().getObject(BLOWKEY);
                    String[] userKeys = userKeysString.split(",");
                    String userKey = "";
                    String userKeyMode = "";
                    for (String userKey1 : userKeys) {
                        if (userKey1.startsWith(_bot.getBotName() + "|")) {
                            String[] botKey = userKey1.split("\\|");
                            if (botKey.length > 1) {
                                userKey = botKey[1];
                                userKeyMode = botKey.length > 2 ? botKey[2] : BlowfishManager.ECB; //Compatibility
                                break;
                            }
                        }
                    }
                    if(userKey.length() > 0) {
                        if (userKeyMode.equalsIgnoreCase(BlowfishManager.ECB) && _bot.getConfig().getDH1080ECBEnabled()) {
                            setBlowCipher(userKey, userKeyMode);
                        } else if (userKeyMode.equalsIgnoreCase(BlowfishManager.CBC) && _bot.getConfig().getDH1080CBCEnabled()) {
                            setBlowCipher(userKey, userKeyMode);
                        } else {
                            logger.warn("Unknown blowfish cipher configured: [{}], Initiating new DH1080 exchange", userKeyMode);
                            _bot.initiateDH1080(_nick);
                        }
                    } else {
                        _bot.initiateDH1080(_nick);
                    }
                } catch (KeyNotFoundException e1) {
                    // Means this user has never set a blowfish key, is safe to proceed
                    logger.debug("Blowfish key has never been set for {}", _ftpUser);
                }
            }
        } catch (NoSuchUserException e) {
            //do nothing
        } catch (UserFileException e) {
            logger.warn("Error loading userfile for {}", _ftpUser, e);
        }
    }

    private void setUserBlowKey(User user) {
        String userKeysString = "";
        try {
            userKeysString = user.getKeyedMap().getObject(BLOWKEY);
        } catch (KeyNotFoundException e1) {
            // Means this user has never set a blowfish key, is safe to proceed
            logger.debug("Blowfish key has never been set for {}", _ftpUser);
        }
        String[] userKeys = userKeysString.split(",");
        boolean foundOld = false;
        StringBuilder userKey = new StringBuilder();
        for (int i = 0; i < userKeys.length; i++) {
            if (userKeys[i].startsWith(_bot.getBotName() + "|")) {
                userKey.append(_bot.getBotName());
                userKey.append("|");
                userKey.append(_blowKey);
                userKey.append("|");
                userKey.append(_blowMode);
                foundOld = true;
            } else {
                userKey.append(userKeys[i]);
            }
            if (i < userKeys.length - 1) {
                userKey.append(",");
            }
        }
        if (!foundOld) {
            if (userKey.length() > 0) {
                userKey.append(",");
            }
            userKey.append(_bot.getBotName());
            userKey.append("|");
            userKey.append(_blowKey);
            userKey.append("|");
            userKey.append(_blowMode);
        }
        user.getKeyedMap().setObject(BLOWKEY, userKey.toString());
        user.commit();
    }

    public String getNick() {
        return _nick;
    }

    /**
     * The user changed nick, private replies now go to the new nick
     *
     * @param nick  The new nick
     * @param ident The new nick!user@host
     */
    protected void setNick(String nick, String ident) {
        _nick = nick;
        _ident = ident;
        _writer = new OutputWriter(_bot, nick, _cipher);
    }

    /**
     * Stores ident as the IRC ident of the ftp user ftpUser for the given bot
     */
    protected static void storeIdent(SiteBot bot, String ftpUser, String ident) {
        String existIdentString = "";
        User user;

        try {
            user = GlobalContext.getGlobalContext().getUserManager().getUserByName(ftpUser);
        } catch (NoSuchUserException e) {
            // can't set ident, just return
            return;
        } catch (UserFileException e) {
            logger.warn("Error loading userfile for {}", ftpUser, e);
            // can't set ident, just return
            return;
        }
        try {
            existIdentString = user.getKeyedMap().getObject(UserManagement.IRCIDENT);
        } catch (KeyNotFoundException e) {
            // Means no existing idents at all, safe to proceed
        }
        boolean foundOld = false;
        String[] existIdents = existIdentString.split(",");
        StringBuilder newIdents = new StringBuilder();
        String sourceBot = bot.getBotName();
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
        logger.info("Set IRC ident to '{}' for {} on bot {}", ident, user.getName(), sourceBot);
    }

    protected OutputWriter getOutputWriter() {
        return _writer;
    }

    protected synchronized ServiceCommand getCommandSession(ArrayList<OutputWriter> outputs, String source) {
        ServiceCommand newSession = new ServiceCommand(_bot, outputs, this, _ident, source);
        _commandSessions.add(newSession);
        return newSession;
    }

    protected synchronized void removeCommandSession(ServiceCommand session) {
        _commandSessions.remove(session);
    }

    protected synchronized boolean hasCommandSessions() {
        return !_commandSessions.isEmpty();
    }

    protected List<ServiceCommand> getCommandSessions() {
        return _commandSessions;
    }
}
