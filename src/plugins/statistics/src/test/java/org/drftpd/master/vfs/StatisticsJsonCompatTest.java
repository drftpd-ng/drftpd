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
package org.drftpd.master.vfs;

import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.master.usermanager.javabeans.BeanUser;
import org.drftpd.master.usermanager.encryptedjavabeans.EncryptedBeanUser;
import org.drftpd.statistics.master.metadata.StatsUserData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Date;

import static org.drftpd.master.vfs.PluginJsonCompat.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A user of the test bed with statistics data (json-compat fixture written by DrFTPD 4.x), password hash replaced.
 */
public class StatisticsJsonCompatTest {

    private final UserManager _um = new UserManager();

    @AfterEach
    public void tearDown() throws Exception {
        _um.cleanUp();
    }

    @Test
    public void bedUserWithStatistics() throws Exception {
        _um.copyFixture("users/bed/lambda.json", "lambda");
        BeanUser user = (BeanUser) _um.loadUser("lambda");
        assertInstanceOf(EncryptedBeanUser.class, user);
        assertEquals("lambda", user.getName());
        assertEquals(7, ((EncryptedBeanUser) user).getEncryption());
        assertEquals(14, user.getKeyedMap().size());
        assertTyped(46, user.getKeyedMap().get(StatsUserData.LOGINS));
        assertEquals(StatsUserData.class, StatsUserData.LOGINS.getOwner());
        assertTyped(3.0F, user.getKeyedMap().get(UserManagement.RATIO));
        assertTyped(new Date(1795718360448L), user.getKeyedMap().get(UserManagement.LASTSEEN));
        assertEquals(3, user.getHostMaskCollection().size());
        assertEquals("*@2001:db8:1:2:*", user.getHostMaskCollection().get(1).getMask());
        user.writeToDisk();
        assertSameState(user, _um.loadUser("lambda"));
    }
}
