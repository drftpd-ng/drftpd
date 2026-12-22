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
package org.drftpd.master.commands.xdupe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The X-DUPE check must look at the file the upload targets. It used to take the first word of the argument:
 * PRET RETR checked a file named "RETR", and a name with spaces was cut at the first space.
 */
public class XDupeUploadTargetTest {

    @Test
    public void storTargetsTheWholeArgument() {
        assertEquals("a.rar", XDupePreHook.uploadTarget("STOR", "a.rar"));
        assertEquals("My Release.nfo", XDupePreHook.uploadTarget("STOR", "My Release.nfo"));
    }

    @Test
    public void pretStorTargetsTheRestOfTheLine() {
        assertEquals("a.rar", XDupePreHook.uploadTarget("PRET", "STOR a.rar"));
        assertEquals("a.rar", XDupePreHook.uploadTarget("PRET", "stor a.rar"));
        assertEquals("My Release.nfo", XDupePreHook.uploadTarget("PRET", "STOR My Release.nfo"));
    }

    @Test
    public void otherPretCommandsAreNotChecked() {
        assertNull(XDupePreHook.uploadTarget("PRET", "RETR a.rar"));
        assertNull(XDupePreHook.uploadTarget("PRET", "LIST"));
        assertNull(XDupePreHook.uploadTarget("PRET", "STOR"));
    }

    @Test
    public void noArgumentIsNotChecked() {
        assertNull(XDupePreHook.uploadTarget("STOR", null));
        assertNull(XDupePreHook.uploadTarget("PRET", " "));
    }
}
