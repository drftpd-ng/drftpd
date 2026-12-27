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
package org.drftpd.dupecheck.master;

import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.InodeHandle;
import org.junit.jupiter.api.Test;

import java.io.FileNotFoundException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The reply for a dupe does not tell the path of a directory that is hidden from the user.
 */
public class DupeCheckHooksTest {

    private static InodeHandle dir(String path, boolean hidden) {
        return new DirectoryHandle(path) {
            @Override
            public boolean isHidden(User user) {
                return hidden;
            }
        };
    }

    private static InodeHandle deleted(String path) {
        return new DirectoryHandle(path) {
            @Override
            public boolean isHidden(User user) throws FileNotFoundException {
                throw new FileNotFoundException(path);
            }
        };
    }

    @Test
    public void aVisibleDupeIsShown() {
        assertEquals("DUPE: /GAMES/Rel-GRP", DupeCheckHooks.dupeMessage(List.of(dir("/GAMES/Rel-GRP", false)), null));
    }

    @Test
    public void aHiddenDupeIsNotShown() {
        assertEquals("DUPE: this name is already on the site",
                DupeCheckHooks.dupeMessage(List.of(dir("/PRE/GRP/Rel-GRP", true)), null));
        assertEquals("DUPE: this name is already on the site",
                DupeCheckHooks.dupeMessage(List.of(deleted("/PRE/GRP/Rel-GRP")), null));
    }

    @Test
    public void theVisibleOneOfSeveralDupesIsShown() {
        assertEquals("DUPE: /GAMES/Rel-GRP", DupeCheckHooks.dupeMessage(
                List.of(dir("/PRE/GRP/Rel-GRP", true), dir("/GAMES/Rel-GRP", false)), null));
    }
}
