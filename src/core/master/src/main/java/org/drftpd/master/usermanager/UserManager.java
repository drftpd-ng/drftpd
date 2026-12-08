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

import org.drftpd.master.cron.TimeEventInterface;
import org.drftpd.slave.exceptions.FileExistsException;

import java.util.Collection;

/**
 * @author mog
 * @version $Id$
 */
public interface UserManager extends TimeEventInterface {

    void init() throws UserFileException, GroupFileException;

    User createUser(String username) throws UserFileException, FileExistsException;

    /**
     * Checks that a new password can be stored with the configured password hash,
     * before an account is created or a password is changed.
     *
     * @throws IllegalArgumentException with a message for the user if the password is refused
     */
    default void checkNewPassword(String password) {
    }

    Group createGroup(String groupname) throws GroupFileException, FileExistsException;

    /**
     * Checks a name for a new user, or for renaming the user oldName (null for a new user), without changing anything.
     *
     * @throws IllegalArgumentException if the name is not allowed
     * @throws UserExistsException      if the name, or a name only differing by case, is taken
     */
    void checkNewUserName(String newName, String oldName) throws UserExistsException;

    /**
     * Checks a name for a new group, or for renaming the group oldName (null for a new group), without changing anything.
     *
     * @throws IllegalArgumentException if the name is not allowed
     * @throws GroupExistsException     if the name, or a name only differing by case, is taken
     */
    void checkNewGroupName(String newName, String oldName) throws GroupExistsException;

    Collection<Group> getAllGroups();

    /**
     * Get all user names in the system.
     */
    Collection<User> getAllUsers();

    Collection<User> getAllUsersByGroup(Group g);

    /**
     * Get user by name.
     */
    User getUserByName(String username) throws NoSuchUserException, UserFileException;

    User getUserByIdent(String ident, String botName) throws NoSuchUserException;

    User getUserByNameUnchecked(String username) throws NoSuchUserException, UserFileException;

    User getUserByNameIncludeDeleted(String argument) throws NoSuchUserException, UserFileException;

    /**
     * Get group by name.
     */
    Group getGroupByName(String groupname) throws NoSuchGroupException, GroupFileException;

    Group getGroupByNameUnchecked(String groupname) throws NoSuchGroupException, GroupFileException;

    boolean isGroupAdminOfUser(User groupadminUser, User requestedUser);

    boolean isGroupAdmin(User user);

    Group getGroupByGroupAdminOfUser(User groupadminUser, User requestedUser);
}
