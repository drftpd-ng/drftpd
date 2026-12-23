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
package org.drftpd.master.commands.dataconnection;

import org.drftpd.master.commands.CommandResponse;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * SSCN must answer 200 like glftpd: cbftp only accepts 200 and failed TLS FXP on DrFTPD sites when it used SSCN.
 */
public class SscnReplyTest {

    @Test
    public void clientModeIs200() {
        CommandResponse r = DataConnectionHandler.sscnReply(true);
        assertEquals(200, r.getCode());
        assertEquals("SSCN:CLIENT METHOD", r.getMessage());
    }

    @Test
    public void serverModeIs200() {
        CommandResponse r = DataConnectionHandler.sscnReply(false);
        assertEquals(200, r.getCode());
        assertEquals("SSCN:SERVER METHOD", r.getMessage());
    }
}
