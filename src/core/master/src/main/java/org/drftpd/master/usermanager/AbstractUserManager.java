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
import org.drftpd.master.event.AnnotationProcessor;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.common.exceptions.DuplicateElementException;
import org.drftpd.common.extensibility.ServiceTypes;
import org.drftpd.common.io.PermissionDeniedException;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.slave.exceptions.FileExistsException;

import java.io.File;
import java.lang.ref.SoftReference;
import java.util.function.Consumer;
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
        user.getKeyedMap().setObject(UserManagement.MONTHLYALLOTMENT, 0L);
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
        return createUser(username, user -> {
        });
    }

    /**
     * Creates a user which is complete before it is saved for the first time.
     *
     * @param setup fills in the new user; if it throws, nothing is saved and the user does not exist
     */
    public synchronized User createUser(String username, Consumer<User> setup)
            throws UserFileException, FileExistsException {
        try {
            checkNewUserName(username, null);
        } catch (UserExistsException e) {
            throw new FileExistsException(e.getMessage());
        }

        User user = createUserImpl(username);
        boolean complete = false;
        try {
            setup.accept(user);
            complete = true;
        } finally {
            if (!complete) {
                _users.remove(username);
            }
        }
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
        try {
            checkNewGroupName(groupname, null);
        } catch (GroupExistsException e) {
            throw new FileExistsException(e.getMessage());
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
     * Checks a name for a new user, or for renaming the user {@code oldName}, without changing anything.
     *
     * @param oldName the user being renamed, null for a new user
     * @throws IllegalArgumentException if the name is not allowed (see {@link NameValidator})
     * @throws UserExistsException      if a user with this name exists (deleted or not), or one whose name
     *                                  only differs by case (the file name is the user name, and file names
     *                                  are case-insensitive on Windows/macOS)
     */
    public synchronized void checkNewUserName(String newName, String oldName) throws UserExistsException {
        NameValidator.checkUserName(newName);
        if (_users.containsKey(newName)) {
            try {
                if (getUserByNameIncludeDeleted(newName).isDeleted()) {
                    // Don't silently replace a deleted account (which may belong to another group)
                    throw new UserExistsException("User " + newName + " is deleted but not purged, purge it first");
                }
            } catch (NoSuchUserException | UserFileException e) {
                // exists but can't be read, still taken
            }
            throw new UserExistsException("User " + newName + " already exists");
        }
        String existing = findCaseVariant(_users.keySet(), newName, oldName);
        if (existing != null) {
            throw new UserExistsException("User " + newName + " already exists as " + existing);
        }
    }

    /**
     * Same as {@link #checkNewUserName(String, String)} for groups. Uses the names of all group files,
     * including the ones that can't be read.
     */
    public synchronized void checkNewGroupName(String newName, String oldName) throws GroupExistsException {
        NameValidator.checkGroupName(newName);
        if (_groups.containsKey(newName)) {
            throw new GroupExistsException("Group " + newName + " already exists");
        }
        String existing = findCaseVariant(_groups.keySet(), newName, oldName);
        if (existing != null) {
            throw new GroupExistsException("Group " + newName + " already exists as " + existing);
        }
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

    /**
     * A group admin may act on a user only when that user is a member of a group the group admin administers.
     * A siteop is never under a group admin, even when the siteop is a member of such a group, and neither is
     * another group admin (of any group): otherwise a group admin could take over a co-admin or the admin of
     * another group. A group admin stays a group admin of themselves.
     */
    public boolean isGroupAdminOfUser(User groupadminUser, User requestedUser) {
        if (requestedUser.isAdmin()) {
            return false;
        }
        if (!requestedUser.getName().equals(groupadminUser.getName()) && isGroupAdmin(requestedUser)) {
            return false;
        }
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

    /**
     * The group whose limits apply when a group admin changes a user: one of the groups the group admin
     * administers that the user is a member of. The user's primary group wins when several match.
     * Returns null when the group admin is not a group admin of that user (see isGroupAdminOfUser).
     */
    public Group getGroupByGroupAdminOfUser(User groupadminUser, User requestedUser) {
        List<Group> groups_admin = new ArrayList<>();

        if (!requestedUser.isAdmin()) {
            List<Group> groups = groupadminUser.getGroups();
            groups.add(groupadminUser.getGroup());

            for (Group g : groups) {
                // The primary group is null when its group file is missing or unreadable
                if (g != null && g.isAdmin(groupadminUser) && requestedUser.isMemberOf(g.getName())
                        && !groups_admin.contains(g)) {
                    groups_admin.add(g);
                }
            }
        }
        if (groups_admin.size() == 1) {
            return groups_admin.get(0);
        }
        if (groups_admin.size() > 1) {
            Group primary = requestedUser.getGroup();
            if (primary != null && groups_admin.contains(primary)) {
                return primary;
            }
            // not the primary group: take the first by name, so the same group always applies
            groups_admin.sort(Comparator.comparing(Group::getName));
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
        // bob -> Bob is allowed, alice -> Bob is not while bob exists
        checkNewUserName(newUsername, oldUser.getName());
        _users.remove(oldUser.getName());
        _users.put(newUsername, new SoftReference<>(oldUser));
    }

    protected synchronized void renameGroup(Group oldGroup, String newGroupname) throws GroupExistsException, GroupFileException {
        checkNewGroupName(newGroupname, oldGroup.getName());
        _groups.remove(oldGroup.getName());
        _groups.put(newGroupname, new SoftReference<>(oldGroup));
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
        Set<Class<? extends UserResetPreHookInterface>> userresetprehooks = ServiceTypes.find(UserResetPreHookInterface.class);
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
        Set<Class<? extends UserResetPostHookInterface>> userresetposthooks = ServiceTypes.find(UserResetPostHookInterface.class);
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
