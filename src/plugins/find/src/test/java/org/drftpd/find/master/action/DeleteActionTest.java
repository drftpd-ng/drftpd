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
package org.drftpd.find.master.action;

import org.drftpd.master.event.AnnotationProcessor;
import org.drftpd.master.event.EventSubscriber;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.nuke.metadata.NukeData;
import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.master.config.FindTestConfig;
import org.drftpd.master.event.UploadRevokedEvent;
import org.drftpd.master.network.Session;
import org.drftpd.master.protocol.MasterProtocolCentral;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.slavemanagement.SlaveManager;
import org.drftpd.master.usermanager.AbstractUser;
import org.drftpd.master.usermanager.AbstractUserManager;
import org.drftpd.master.usermanager.Group;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.LinkHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileNotFoundException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SITE FIND -delete has to take back credits and stats the way DELE does, which the statistics plugin does for an
 * UploadRevokedEvent: once per deleted file, with the details of the file as it was.
 */
public class DeleteActionTest {

    private static final String BASE = "/FindDeleteTest";

    @TempDir
    File _tmp;

    private final List<UploadRevokedEvent> _events = new ArrayList<>();
    private final FakeUserManager _users = new FakeUserManager();
    private DirectoryHandle _base;
    private Session _session;

    @BeforeEach
    void setUp() throws Exception {
        TestContext gctx = new TestContext(_users);
        File perms = new File(_tmp, "perms.conf");
        Files.writeString(perms.toPath(), "delete " + BASE + "/locked* !*\ndelete * *\n");
        Field configField = GlobalContext.class.getDeclaredField("_config");
        configField.setAccessible(true);
        FindTestConfig config = new FindTestConfig(perms);
        configField.set(gctx, config);
        config.reload();

        deleteBase();
        new DirectoryHandle("/").createDirectoryUnchecked(BASE.substring(1), "drftpd", "drftpd");
        _base = new DirectoryHandle(BASE);

        User op = new FakeUser("op", _users);
        _session = new Session() {
            @Override
            public User getUserNull(String user) {
                return op;
            }

            @Override
            public boolean isSecure() {
                return false;
            }

            @Override
            public void printOutput(Object o) {
            }

            @Override
            public void printOutput(int code, Object o) {
            }
        };
        AnnotationProcessor.process(this);
    }

    @AfterEach
    void tearDown() {
        AnnotationProcessor.unprocess(this);
        deleteBase();
    }

    @EventSubscriber
    public void onUploadRevoked(UploadRevokedEvent event) {
        _events.add(event);
    }

    private static void deleteBase() {
        try {
            new DirectoryHandle("/").getInodeHandleUnchecked(BASE.substring(1)).deleteUnchecked();
        } catch (FileNotFoundException ignored) {
        }
    }

    private FileHandle upload(DirectoryHandle dir, String name, String owner) throws Exception {
        FileHandle file = dir.createFileUnchecked(name, owner, "drftpd", new RemoteSlave("slave1"));
        file.setSize(1000L);
        file.setXfertime(250L);
        file.setLastModified(1_600_000_000_000L);
        return file;
    }

    private String exec(DeleteAction action, String path) {
        CommandRequest request = new CommandRequest("SITE FIND", "-delete", _base, "op", _session, new Properties());
        return action.exec(request, path.endsWith("lnk") ? new LinkHandle(path) : new FileHandle(path));
    }

    private boolean exists(String name) {
        try {
            _base.getInodeHandleUnchecked(name);
            return true;
        } catch (FileNotFoundException e) {
            return false;
        }
    }

    @Test
    void deletingAFileRevokesTheUploadOnce() throws Exception {
        DirectoryHandle release = _base.createDirectoryUnchecked("rel", "drftpd", "drftpd");
        long uploaded = upload(release, "a.rar", "racer").creationTime();
        _users.add("racer");
        DeleteAction action = new DeleteAction();

        assertEquals("Deleted " + BASE + "/rel/a.rar", exec(action, BASE + "/rel/a.rar"));

        assertFalse(exists("rel/a.rar"));
        assertFalse(action.failed());
        assertEquals(1, _events.size());
        UploadRevokedEvent event = _events.get(0);
        assertEquals(BASE + "/rel", event.getDirectory().getPath());
        assertEquals("a.rar", event.getFileName());
        assertEquals("racer", event.getUsername());
        assertEquals(1000L, event.getSize());
        assertEquals(250L, event.getXferTime());
        // not the time of the file, which MFMT can change
        assertEquals(uploaded + 250L, event.getUploadTime());
    }

    @Test
    void aFileInANukedReleaseRevokesNothing() throws Exception {
        DirectoryHandle release = _base.createDirectoryUnchecked("[NUKED]-rel", "drftpd", "drftpd");
        DirectoryHandle cd1 = release.createDirectoryUnchecked("CD1", "drftpd", "drftpd");
        upload(release, "a.rar", "racer");
        upload(cd1, "b.rar", "racer");
        upload(_base, "c.rar", "racer");
        _users.add("racer");
        release.addPluginMetaData(NukeData.NUKEDATA, new NukeData());

        assertEquals("Deleted " + release.getPath() + "/a.rar", exec(new DeleteAction(), release.getPath() + "/a.rar"));
        assertEquals("Deleted " + cd1.getPath() + "/b.rar", exec(new DeleteAction(), cd1.getPath() + "/b.rar"));
        assertFalse(exists("[NUKED]-rel/a.rar"));
        assertFalse(exists("[NUKED]-rel/CD1/b.rar"));
        assertTrue(_events.isEmpty(), "the nuke took the credits already");

        exec(new DeleteAction(), BASE + "/c.rar");
        assertEquals(1, _events.size(), "a file next to the nuked release is not nuked");
    }

    @Test
    void theNukePrefixAloneIsNotANuke() throws Exception {
        DirectoryHandle release = _base.createDirectoryUnchecked("[NUKED]-fake", "racer", "drftpd");
        upload(release, "a.rar", "racer");
        _users.add("racer");

        exec(new DeleteAction(), release.getPath() + "/a.rar");

        assertEquals(1, _events.size(), "anybody can create a directory with that name");
    }

    @Test
    void theCreditsAreLeftToTheStatisticsPlugin() throws Exception {
        upload(_base, "a.rar", "racer");
        User racer = _users.add("racer");
        racer.getKeyedMap().setObject(UserManagement.RATIO, 3f);
        racer.setCredits(5000L);

        exec(new DeleteAction(), BASE + "/a.rar");

        // no statistics plugin here: nothing is taken back, as with DELE
        assertEquals(5000L, racer.getCredits());
    }

    @Test
    void aMissingUploaderIsReportedAndTheFileIsStillDeleted() throws Exception {
        upload(_base, "a.rar", "gone");
        DeleteAction action = new DeleteAction();

        String reply = exec(action, BASE + "/a.rar");

        assertEquals("Deleted " + BASE + "/a.rar - User gone does not exist, cannot remove credits on deletion", reply);
        assertFalse(exists("a.rar"));
        assertTrue(action.failed(), "the note is shown with -quiet too");
    }

    @Test
    void aDeniedDeleteRevokesNothing() throws Exception {
        upload(_base.createDirectoryUnchecked("locked", "drftpd", "drftpd"), "a.rar", "racer");
        _users.add("racer");
        DeleteAction action = new DeleteAction();

        assertEquals("Access denied for " + BASE + "/locked/a.rar", exec(action, BASE + "/locked/a.rar"));

        assertTrue(exists("locked/a.rar"));
        assertTrue(action.failed());
        assertTrue(_events.isEmpty());
    }

    @Test
    void deletingALinkKeepsItsTargetAndRevokesNothing() throws Exception {
        upload(_base, "a.rar", "racer");
        _base.createLinkUnchecked("lnk", BASE + "/a.rar", "racer", "drftpd");
        _users.add("racer");

        assertEquals("Deleted " + BASE + "/lnk", exec(new DeleteAction(), BASE + "/lnk"));

        assertFalse(exists("lnk"));
        assertTrue(exists("a.rar"));
        assertTrue(_events.isEmpty());
    }

    private static class TestContext extends GlobalContext {
        TestContext(AbstractUserManager users) {
            _gctx = this;
            _usermanager = users;
            _slaveManager = new FakeSlaveManager();
        }
    }

    private static class FakeSlaveManager extends SlaveManager {
        FakeSlaveManager() {
            super("Test Framework");
            _central = new MasterProtocolCentral();
        }

        @Override
        public RemoteSlave getRemoteSlave(String name) {
            return new RemoteSlave(name);
        }

        @Override
        public void deleteOnAllSlaves(DirectoryHandle directory) {
            // no slaves here
        }
    }

    private static class FakeUser extends AbstractUser {
        private final FakeUserManager _manager;

        FakeUser(String name, FakeUserManager manager) {
            super(name);
            _manager = manager;
        }

        @Override
        public AbstractUserManager getUserManager() {
            return _manager;
        }

        @Override
        public AbstractUserManager getAbstractUserManager() {
            return _manager;
        }

        @Override
        public void writeToDisk() {
        }

        @Override
        public void commit() {
        }

        @Override
        public void purge() {
        }

        @Override
        public void rename(String name) {
        }

        @Override
        public boolean checkPassword(String password) {
            return false;
        }

        @Override
        public void setPassword(String password) {
        }

        @Override
        public String descriptiveName() {
            return getName();
        }
    }

    private static class FakeUserManager extends AbstractUserManager {
        private final List<User> _known = new ArrayList<>();

        User add(String name) {
            User user = new FakeUser(name, this);
            _known.add(user);
            return user;
        }

        @Override
        public User getUserByName(String name) throws NoSuchUserException {
            return _known.stream().filter(u -> u.getName().equals(name)).findFirst()
                    .orElseThrow(() -> new NoSuchUserException(name));
        }

        @Override
        public User getUserByNameUnchecked(String name) throws NoSuchUserException {
            return getUserByName(name);
        }

        @Override
        public Group getGroupByNameUnchecked(String name) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected User createUserImpl(String name) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected Group createGroupImpl(String name) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected File getUserpathFile() {
            throw new UnsupportedOperationException();
        }

        @Override
        protected File getUserFile(String name) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected File getGroupFile(String name) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Collection<Group> getAllGroups() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Collection<User> getAllUsers() {
            return _known;
        }
    }
}
