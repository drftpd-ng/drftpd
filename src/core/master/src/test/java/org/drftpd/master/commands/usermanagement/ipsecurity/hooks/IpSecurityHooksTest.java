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
package org.drftpd.master.commands.usermanagement.ipsecurity.hooks;

import org.drftpd.common.util.HostMask;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class IpSecurityHooksTest {

    @Test
    public void testRangeError() {
        assertNull(IpSecurityHooks.getRangeError(new HostMask("*@10.0.0.0/22")));
        assertNull(IpSecurityHooks.getRangeError(new HostMask("ident@2001:db8::/48")));
        assertNull(IpSecurityHooks.getRangeError(new HostMask("*@10.0.0.*")));
        assertNull(IpSecurityHooks.getRangeError(new HostMask("*@*.example.com")));
        assertEquals("Invalid network range 10.0.0.0/33: the prefix length must be 0 to 32 for IPv4",
                IpSecurityHooks.getRangeError(new HostMask("*@10.0.0.0/33")));
        assertEquals("Invalid network range example.com/24: 'example.com' is not an IPv4 or IPv6 address",
                IpSecurityHooks.getRangeError(new HostMask("*@example.com/24")));
    }

    @Test
    public void testInvalidRangeIsRefusedBeforeTheUserIsAdded() {
        CommandRequest request = new CommandRequest("newuser password *@10.0.0.0/33,", "SITE ADDUSER",
                new DirectoryHandle("/"), "siteop");
        request.setAllowed(true);
        new IpSecurityHooks().doIpSecurityADDUSERPreCheck(request);
        assertFalse(request.isAllowed());
        assertEquals(501, request.getDeniedResponse().getCode());
        assertEquals("Invalid network range 10.0.0.0/33: the prefix length must be 0 to 32 for IPv4",
                request.getDeniedResponse().getMessage());
    }
}
