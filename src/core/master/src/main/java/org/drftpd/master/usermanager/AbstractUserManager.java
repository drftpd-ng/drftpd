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
package org.drftpd.master.usermanager;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bushe.swing.event.annotation.AnnotationProcessor;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.common.exceptions.DuplicateElementException;
import org.drftpd.common.io.PermissionDeniedException;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.slave.exceptions.FileExistsException;
import org.reflections.Reflections;

import java.io.File;
import java.lang.ref.SoftReference;
import java.util.*;

/**
 * This is the base class of all the user manager classes. If we want to add a
 * new user manager, we have to override this class.
 *
 * @author <a href="mailto:rana_b@yahoo.com">Rana Bhattacharyya </a>
 * @version $Id$
 */
public abstract class AbstractUserManager implements UserManager {

    private static final Logger logger = LogManager.getLogger(AbstractUserManager.class);

    protected HashMap<String, SoftReference<User>> _users;
    protected HashMap<String, SoftReference<Group>> _groups;

    private ArrayList<UserResetPreHookInterface> _preResetHooks = new ArrayList<>();

    private ArrayList<UserResetPostHookInterface> _postResetHooks = new ArrayList<>();

    public static GlobalContext getGlobalContext() {
        return GlobalContext.getGlobalContext();
    }

    public void init() throws UserFileException, GroupFileException {
        // Subscribe to events
        AnnotationProcessor.process(this);
        loadResetHooks();
    }

    protected abstract File getUserpathFile();

    protected void createSiteopUser() {
        Group group = createGroupImpl("drftpd");
        group.setGroupSlots(0);
        group.setLeechSlots(0);
        group.commit();
        User user = createUserImpl("drftpd");
        user.setGroup(group);
        user.setPassword("drftpd");
        user.getKeyedMap().setObject(UserManagement.RATIO, (float) 0);
        user.getKeyedMap().setObject(UserManagement.MAXLOGINS, 0);
        user.getKeyedMap().setObject(UserManagement.MAXLOGINSIP, 0);
        user.getKeyedMap().setObject(UserManagement.MAXSIMUP, 0);
        user.getKeyedMap().setObject(UserManagement.MAXSIMDN, 0);
        // user.getKeyedMap().setObject(Statistics.LOGINS,0);
        user.getKeyedMap().setObject(UserManagement.CREATED, new Date());
        user.getKeyedMap().setObject(UserManagement.LASTSEEN, new Date());
        user.getKeyedMap().setObject(UserManagement.WKLYALLOTMENT, 0L);
        user.getKeyedMap().setObject(UserManagement.COMMENT, "Auto-Generated");
        user.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        user.getKeyedMap().setObject(UserManagement.TAGLINE, "drftpd");
        user.getKeyedMap().setObject(UserManagement.BANTIME, new Date());
        // user.getKeyedMap().setObject(Nuke.NUKED,0);
        // user.getKeyedMap().setObject(Nuke.NUKEDBYTES,new Long(0));

        try {
            user.addIPMask("*@127.0.0.1");
            user.addIPMask("*@0:0:0:0:0:0:0:1");
        } catch (DuplicateElementException ignored) {
        }

        try {
            Group g = createGroupImpl("siteop");
            g.setGroupSlots(0);
            g.setLeechSlots(0);
            g.commit();
            user.addSecondaryGroup(g);
        } catch (DuplicateElementException ignored) {
        }

        user.commit();
    }

    public synchronized User createUser(String username) throws UserFileException, FileExistsException {
        NameValidator.checkUserName(username);
        try {
            User old = getUserByNameIncludeDeleted(username);
            if (old.isDeleted()) {
                // Don't silently replace a deleted account (which may belong to another group)
                throw new FileExistsException("User " + username + " is deleted but not purged, purge it first");
            }
            // bad, .json file already exists.
            throw new FileExistsException("User " + username + " already exists");
        } catch (NoSuchUserException e) {
            // good, no such user was found. create it!
        }
        // The file name is the user name: refuse a name that only differs by case (same file on Windows/macOS)
        String existing = findCaseVariant(_users.keySet(), username, null);
        if (existing != null) {
            throw new FileExistsException("User " + username + " already exists as " + existing);
        }

        User user = createUserImpl(username);
        user.commit();
        // The commit logs and swallows a write error: don't keep an account that only exists in memory
        if (!isSaved(getUserFile(username))) {
            _users.remove(username);
            logger.error("User {} could not be saved to {}", username, getUserFile(username));
            throw new UserFileException("User " + username + " could not be saved");
        }

        return user;
    }

    public synchronized Group createGroup(String groupname) throws GroupFileException, FileExistsException {
        NameValidator.checkGroupName(groupname);
        try {
            getGroupByName(groupname);
            // bad, .json file already exists.
            throw new FileExistsException("Group " + groupname + " already exists");
        } catch (NoSuchGroupException e) {
            // good, no such group was found. create it!
        }
        String existing = findCaseVariant(_groups.keySet(), groupname, null);
        if (existing != null) {
            throw new FileExistsException("Group " + groupname + " already exists as " + existing);
        }

        Group group = createGroupImpl(groupname);
        group.commit();
        if (!isSaved(getGroupFile(groupname))) {
            _groups.remove(groupname);
            logger.error("Group {} could not be saved to {}", groupname, getGroupFile(groupname));
            throw new GroupFileException("Group " + groupname + " could not be saved");
        }

        return group;
    }

    /**
     * @return a name of {@code names} equal to {@code name} ignoring case but not exactly equal,
     * other than {@code exclude}, or null if there is none
     */
    static String findCaseVariant(Collection<String> names, String name, String exclude) {
        for (String other : names) {
            if (other.equalsIgnoreCase(name) && !other.equals(name) && !other.equals(exclude)) {
                return other;
            }
        }
        return null;
    }

    private static boolean isSaved(File file) {
        return file.isFile() && file.length() > 0;
    }

    protected abstract User createUserImpl(String username);

    protected abstract Group createGroupImpl(String groupname);

    /**
     * final for now to remove duplicate implementations
     */
    public synchronized void deleteUser(String username) {
        if (!getUserFile(username).delete())
            throw new RuntimeException(new PermissionDeniedException());
        _users.remove(username);
    }

    public synchronized void deleteGroup(String groupname) {
        if (!getGroupFile(groupname).delete())
            throw new RuntimeException(new PermissionDeniedException());
        _groups.remove(groupname);
    }

    protected abstract File getUserFile(String username);

    protected abstract File getGroupFile(String groupname);

    public abstract Collection<Group> getAllGroups();

    /**
     * Get all user names in the system.
     */
    public abstract Collection<User> getAllUsers();

    public Collection<User> getAllUsersByGroup(Group g) {
        Collection<User> c = new ArrayList<>();

        for (User user : getAllUsers()) {

            if (user.isMemberOf(g.getName())) {
                c.add(user);
            }
        }

        return c;
    }

    public boolean isGroupAdminOfUser(User groupadminUser, User requestedUser) {
        List<Group> groups = groupadminUser.getGroups();
        groups.add(groupadminUser.getGroup());

        // Then check secondary groups
        for (Group g : groups) {
            // The primary group is null when its group file is missing or unreadable
            if (g != null && g.isAdmin(groupadminUser)) {
                if (requestedUser.isMemberOf(g.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean isGroupAdmin(User user) {
        List<Group> groups = user.getGroups();
        groups.add(user.getGroup());

        // Then check secondary groups
        for (Group g : groups) {
            // The primary group is null when its group file is missing or unreadable
            if (g != null && g.isAdmin(user)) {
                return true;
            }
        }
        return false;
    }

    public Group getGroupByGroupAdminOfUser(User groupadminUser, User requestedUser) {
        List<Group> groups_admin = new ArrayList<>();

        List<Group> groups = groupadminUser.getGroups();
        groups.add(groupadminUser.getGroup());

        for (Group g : groups) {
            // The primary group is null when its group file is missing or unreadable
            if (g != null && g.isAdmin(groupadminUser)) {
                groups_admin.add(g);
            }
        }
        // TODO: Think about if we could return more than one group here, but for now we only accept one group to match here
        if (groups_admin.size() == 1) {
            return groups_admin.get(0);
        }
        logger.debug("[getGroupByGroupAdminOfUser] We were unable to find a match between [user:{}]'s groups and [user:{}] as group admin. Groups found are: [{}]", requestedUser.getName(), groupadminUser.getName(), groups_admin.size());
        return null;
    }

    public User getUserByNameIncludeDeleted(String username) throws NoSuchUserException, UserFileException {
        return getUserByNameUnchecked(username);
    }

    public User getUserByName(String username) throws NoSuchUserException, UserFileException {
        User user = getUserByNameIncludeDeleted(username);

        if (user.isDeleted()) {
            throw new NoSuchUserException(user.getName() + " is deleted");
        }

        return user;
    }

    public Group getGroupByName(String groupname) throws NoSuchGroupException, GroupFileException {
        return getGroupByNameUnchecked(groupname);
    }

    public User getUserByIdent(String ident, String botName) throws NoSuchUserException {
        for (User user : getAllUsers()) {
            try {
                String uidentList = user.getKeyedMap().getObject(UserManagement.IRCIDENT);
                if (identListContains(uidentList, botName, ident)) {
                    return user;
                }
            } catch (KeyNotFoundException ignored) {
            }
        }
        throw new NoSuchUserException("No user found with ident = " + ident);
    }

    /**
     * Tells whether a user's stored IRC idents (comma separated "botname|nick!user@host" entries, as written
     * by the sitebot's IDENT command) contain exactly this bot and ident.
     * The comparison is literal: the nick, user and host come from the IRC server and are not a pattern.
     */
    public static boolean identListContains(String identList, String botName, String ident) {
        if (identList == null || botName == null || ident == null) {
            return false;
        }
        String wanted = botName + "|" + ident;
        for (String stored : identList.split(",")) {
            if (stored.equals(wanted)) {
                return true;
            }
        }
        return false;
    }

    public abstract User getUserByNameUnchecked(String username) throws NoSuchUserException, UserFileException;

    public abstract Group getGroupByNameUnchecked(String groupname) throws NoSuchGroupException, GroupFileException;

    protected synchronized void renameUser(User oldUser, String newUsername) throws UserExistsException, UserFileException {
        NameValidator.checkUserName(newUsername);
        if (_users.containsKey(newUsername)) {
            throw new UserExistsException("user " + newUsername + " exists");
        }
        // bob -> Bob is allowed, alice -> Bob is not while bob exists
        String existing = findCaseVariant(_users.keySet(), newUsername, oldUser.getName());
        if (existing != null) {
            throw new UserExistsException("user " + newUsername + " exists as " + existing);
        }

        try {
            getUserByNameUnchecked(newUsername);
        } catch (NoSuchUserException e) {
            _users.remove(oldUser.getName());
            _users.put(newUsername, new SoftReference<>(oldUser));
        }
    }

    protected synchronized void renameGroup(Group oldGroup, String newGroupname) throws GroupExistsException, GroupFileException {
        NameValidator.checkGroupName(newGroupname);
        String existing = findCaseVariant(_groups.keySet(), newGroupname, oldGroup.getName());
        if (existing != null) {
            throw new GroupExistsException("group " + newGroupname + " exists as " + existing);
        }
        if (!_groups.containsKey(newGroupname)) {
            try {
                getGroupByNameUnchecked(newGroupname);
            } catch (NoSuchGroupException e) {
                _groups.remove(oldGroup.getName());
                _groups.put(newGroupname, new SoftReference<>(oldGroup));
                return;
            }
        }

        throw new GroupExistsException("group " + newGroupname + " exists");
    }

    /*
     * (non-Javadoc)
     *
     * @see org.drftpd.master.cron.TimeEventInterface#resetDay(java.util.Date)
     */
    public void resetDay(Date d) {
        logger.debug("in resetDay");
        // Run pre reset hooks
        for (UserResetPreHookInterface preHook : _preResetHooks) {
            preHook.resetDay(d);
        }
        for (User user : getAllUsers()) {
            user.resetDay(d);
            user.commit();
        }
        // Run post reset hooks
        for (UserResetPostHookInterface postHook : _postResetHooks) {
            postHook.resetDay(d);
        }
    }

    /*
     * (non-Javadoc)
     *
     * @see org.drftpd.master.cron.TimeEventInterface#resetHour(java.util.Date)
     */
    public void resetHour(Date d) {
        logger.debug("in resetHour");
        // Run pre reset hooks
        for (UserResetPreHookInterface preHook : _preResetHooks) {
            preHook.resetHour(d);
        }
        for (User user : getAllUsers()) {
            user.resetHour(d);
            user.commit();
        }
        // Run post reset hooks
        for (UserResetPostHookInterface postHook : _postResetHooks) {
            postHook.resetHour(d);
        }
    }

    /*
     * (non-Javadoc)
     *
     * @see org.drftpd.master.cron.TimeEventInterface#resetMonth(java.util.Date)
     */
    public void resetMonth(Date d) {
        logger.debug("in resetMonth");
        // Run pre reset hooks
        for (UserResetPreHookInterface preHook : _preResetHooks) {
            preHook.resetMonth(d);
        }
        for (User user : getAllUsers()) {
            user.resetMonth(d);
            user.commit();
        }
        // Run post reset hooks
        for (UserResetPostHookInterface postHook : _postResetHooks) {
            postHook.resetMonth(d);
        }
    }

    /*
     * (non-Javadoc)
     *
     * @see org.drftpd.master.cron.TimeEventInterface#resetWeek(java.util.Date)
     */
    public void resetWeek(Date d) {
        logger.debug("in resetWeek");
        // Run pre reset hooks
        for (UserResetPreHookInterface preHook : _preResetHooks) {
            preHook.resetWeek(d);
        }
        for (User user : getAllUsers()) {
            user.resetWeek(d);
            user.commit();
        }
        // Run post reset hooks
        for (UserResetPostHookInterface postHook : _postResetHooks) {
            postHook.resetWeek(d);
        }

    }

    /*
     * (non-Javadoc)
     *
     * @see org.drftpd.master.cron.TimeEventInterface#resetYear(java.util.Date)
     */
    public void resetYear(Date d) {
        logger.debug("in resetYear");
        // Run pre reset hooks
        for (UserResetPreHookInterface preHook : _preResetHooks) {
            preHook.resetYear(d);
        }
        for (User user : getAllUsers()) {
            user.resetYear(d);
            user.commit();
        }
        // Run post reset hooks
        for (UserResetPostHookInterface postHook : _postResetHooks) {
            postHook.resetYear(d);
        }
    }

    private void loadResetHooks() {
        // Deal with prehooks
        ArrayList<UserResetPreHookInterface> prehooks = new ArrayList<>();
        Set<Class<? extends UserResetPreHookInterface>> userresetprehooks = new Reflections("org.drftpd").getSubTypesOf(UserResetPreHookInterface.class);
        try {
            for (Class<? extends UserResetPreHookInterface> userresetprehook : userresetprehooks) {
                UserResetPreHookInterface hook = userresetprehook.getConstructor().newInstance();
                hook.init();
                prehooks.add(hook);
            }
        } catch (Exception e) {
            logger.error("Failed to load plugins of UserResetPreHookInterface for UserManager", e);
        }
        logger.debug("Loaded [{}] pre hooks for user reset", prehooks.size());
        _preResetHooks = prehooks;

        // Deal with posthooks
        ArrayList<UserResetPostHookInterface> posthooks = new ArrayList<>();
        Set<Class<? extends UserResetPostHookInterface>> userresetposthooks = new Reflections("org.drftpd").getSubTypesOf(UserResetPostHookInterface.class);
        try {
            for (Class<? extends UserResetPostHookInterface> userresetposthook : userresetposthooks) {
                UserResetPostHookInterface hook = userresetposthook.getConstructor().newInstance();
                hook.init();
                posthooks.add(hook);
            }
        } catch (Exception e) {
            logger.error("Failed to load plugins of UserResetPostHookInterface for UserManager", e);
        }
        logger.debug("Loaded [{}] post hooks for user reset", posthooks.size());
        _postResetHooks = posthooks;
    }

}
