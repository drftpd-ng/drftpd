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
package org.drftpd.master.commands.usermanagement.expireduser;

import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.ImproperUsageException;
import org.drftpd.master.commands.usermanagement.expireduser.metadata.ExpiredUserData;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.tests.DummyUser;
import org.drftpd.master.tests.DummyUserManager;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Properties;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Pins which dates SITE SETEXPIRE accepts and which instant is stored. */
public class ExpiredUserSetExpireTest {

    private static String setExpire(String date) {
        DummyUser user = new DummyUser("bob", new DummyUserManager()) {
            @Override
            public void commit() {
            }
        };
        BaseFtpConnection conn = new BaseFtpConnection() {
            @Override
            public User getUserNull(String userName) {
                return user;
            }
        };
        CommandRequest request = new CommandRequest("SITE SETEXPIRE", "bob " + date, new DirectoryHandle("/"),
                null, conn, new Properties());
        try {
            new ExpiredUser().doSITE_SETEXPIRE(request);
        } catch (ImproperUsageException e) {
            return "rejected";
        }
        Date expires = user.getKeyedMap().getObject(ExpiredUserData.EXPIRES, null);
        return expires.getClass().getSimpleName() + " " + Instant.ofEpochMilli(expires.getTime());
    }

    @Test
    public void expiryDates() {
        TimeZone saved = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Paris"));
            List<String> out = new ArrayList<>();
            // lenient, like SimpleDateFormat: fields roll over, text after the date is ignored
            for (String date : new String[]{"2027-01-31", "2027-03-28", "2027-13-45", "2027-1-5", "27-01-31",
                    "2027-01-31 garbage", "20270131", "31.01.2027", "soon"}) {
                out.add(date + " = " + setExpire(date));
            }
            assertEquals("""
                2027-01-31 = Date 2027-01-30T23:00:00Z
                2027-03-28 = Date 2027-03-27T23:00:00Z
                2027-13-45 = Date 2028-02-13T23:00:00Z
                2027-1-5 = Date 2027-01-04T23:00:00Z
                27-01-31 = Date 0027-01-28T23:00:00Z
                2027-01-31 garbage = Date 2027-01-30T23:00:00Z
                20270131 = rejected
                31.01.2027 = rejected
                soon = rejected""", String.join("\n", out));
        } finally {
            TimeZone.setDefault(saved);
        }
    }
}
