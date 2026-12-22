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
package org.drftpd.master.commands.dir;

import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.network.Session;
import org.drftpd.master.tests.DummyUser;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.InodeHandle;
import org.junit.jupiter.api.Test;

import java.io.FileNotFoundException;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The names given to SITE LINK and RNTO follow the rules of MKD. */
public class SiteLinkNameTest {

    /** Fails the test as soon as the directory is used: a bad name is refused before that. */
    private static class UntouchedDirectory extends DirectoryHandle {
        UntouchedDirectory() {
            super("/");
        }

        @Override
        public InodeHandle getInodeHandleUnchecked(String name) {
            throw new AssertionError("the link target was looked up: " + name);
        }
    }

    private static class SiteopSession extends Session {
        @Override
        public User getUserNull(String user) {
            return new DummyUser(user);
        }

        @Override
        public boolean isSecure() {
            return true;
        }

        @Override
        public void printOutput(Object o) {
        }

        @Override
        public void printOutput(int code, Object o) {
        }
    }

    @Test
    public void aPathIsRefusedAsLinkName() throws Exception {
        for (String name : new String[]{"/A/link", "A/link", "../link", "..", ".", "A\\link", "link*"}) {
            CommandResponse response = new Dir().doSITE_LINK(new CommandRequest("SITE LINK", "target " + name,
                    new UntouchedDirectory(), "siteop", new SiteopSession(), new Properties()));
            assertEquals(553, response.getCode(), name);
        }
    }

    @Test
    public void rntoRefusesANameThatMkdRefuses() {
        DirectoryHandle root = new DirectoryHandle("/") {
            @Override
            public DirectoryHandle getDirectory(String path, User user) throws FileNotFoundException {
                if (path.equals("/")) {
                    return this;
                }
                throw new FileNotFoundException(path);
            }
        };
        for (String name : new String[]{"..\\up", "..\\..\\..\\x", "a\\b", "a*b"}) {
            Session session = new SiteopSession();
            session.setObject(Dir.RENAMEFROM, new FileHandle("/file.bin") {
                @Override
                public void renameTo(User user, InodeHandle to) {
                    throw new AssertionError("renamed to " + to.getPath());
                }
            });
            CommandResponse response = new Dir().doRNTO(new CommandRequest("RNTO", name, root, "siteop", session,
                    new Properties()));
            assertEquals(553, response.getCode(), name);
        }
    }
}
