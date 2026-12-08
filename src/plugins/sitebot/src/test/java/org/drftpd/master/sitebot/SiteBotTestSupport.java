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

import org.drftpd.master.GlobalContext;
import org.drftpd.master.sitebot.config.SiteBotConfig;
import org.drftpd.master.usermanager.AbstractUser;
import org.drftpd.master.usermanager.AbstractUserManager;
import org.drftpd.master.usermanager.Group;
import org.drftpd.master.usermanager.NoSuchGroupException;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.UserManager;

import java.io.File;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * In memory user database and a SiteBot that is set up without connecting, for sitebot tests.
 */
public class SiteBotTestSupport {

    public static final String BOT_NAME = "testbot";

    /**
     * Installs a GlobalContext with an empty in memory user manager and returns that manager.
     */
    public static synchronized TestUserManager installUserManager() {
        TestUserManager um = new TestUserManager();
        if (_context == null) {
            // Scans the class path, only do it once
            _context = new TestGlobalContext();
        }
        _context.install(um);
        return um;
    }

    private static TestGlobalContext _context;

    /**
     * A SiteBot with its configuration loaded but not connected
     */
    public static SiteBot newBot() throws Exception {
        SiteBot bot = new SiteBot("unused/");
        Properties p = SiteBotSaslConnectTest.baseProperties(6667, false);
        p.setProperty("bot.name", BOT_NAME);
        // keys stored in cbc mode are used (no DH1080 exchange, it is disabled)
        p.setProperty("blowfish.dh1080.cbc", "true");
        setField(bot, "_config", new SiteBotConfig(p));
        setField(bot, "_name", BOT_NAME);
        setField(bot, "_hostMask", "drftpd!drftpd@localhost");
        return bot;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = SiteBot.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    static class TestGlobalContext extends GlobalContext {
        void install(AbstractUserManager um) {
            _usermanager = um;
            _gctx = this;
        }
    }

    public static class TestUserManager extends AbstractUserManager {
        private final Map<String, User> _byName = new LinkedHashMap<>();

        // Called on every getAllUsers() (the lookup by IRC ident)
        public volatile Runnable onGetAllUsers;

        public TestUser add(String name, String password) {
            TestUser user = new TestUser(name, password, this);
            _byName.put(name, user);
            return user;
        }

        @Override
        protected File getUserpathFile() {
            throw new UnsupportedOperationException();
        }

        @Override
        protected User createUserImpl(String username) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected Group createGroupImpl(String groupname) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected File getUserFile(String username) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected File getGroupFile(String groupname) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Collection<Group> getAllGroups() {
            return new ArrayList<>();
        }

        @Override
        public Collection<User> getAllUsers() {
            if (onGetAllUsers != null) {
                onGetAllUsers.run();
            }
            return new ArrayList<>(_byName.values());
        }

        @Override
        public User getUserByNameUnchecked(String username) throws NoSuchUserException {
            User user = username == null ? null : _byName.get(username);
            if (user == null) {
                throw new NoSuchUserException("No such user " + username);
            }
            return user;
        }

        @Override
        public Group getGroupByNameUnchecked(String groupname) throws NoSuchGroupException {
            throw new NoSuchGroupException("No such group " + groupname);
        }

        @Override
        public void init() {
        }
    }

    public static class TestUser extends AbstractUser {
        private final TestUserManager _um;
        private String _password;

        TestUser(String name, String password, TestUserManager um) {
            super(name);
            _password = password;
            _um = um;
        }

        private boolean _deleted = false;

        @Override
        public boolean isDeleted() {
            return _deleted;
        }

        @Override
        public void setDeleted(boolean deleted) {
            // AbstractUser moves the user to a "deleted" group, no groups here
            _deleted = deleted;
        }

        @Override
        public AbstractUserManager getAbstractUserManager() {
            return _um;
        }

        @Override
        public UserManager getUserManager() {
            return _um;
        }

        @Override
        public boolean checkPassword(String password) {
            return _password != null && _password.equals(password);
        }

        @Override
        public void setPassword(String password) {
            _password = password;
        }

        @Override
        public void commit() {
        }

        @Override
        public void writeToDisk() {
        }

        @Override
        public void purge() {
        }

        @Override
        public Group getGroup() {
            // no groups in these tests
            return null;
        }

        @Override
        public String descriptiveName() {
            return getName();
        }
    }
}
