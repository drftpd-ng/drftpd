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
package org.drftpd.archive.master.archivetypes;

import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArchiveTypeTodirectoryTest {
    private static SectionInterface section(String name, String path) {
        return new SectionInterface() {
            public DirectoryHandle getBaseDirectory() {
                return new DirectoryHandle(path);
            }

            public DirectoryHandle getCurrentDirectory() {
                return new DirectoryHandle(path);
            }

            public Set<DirectoryHandle> getDirectories() {
                return Set.of();
            }

            public String getName() {
                return name;
            }

            public String getColor() {
                return "15";
            }
        };
    }

    @Test
    void realSectionIsUsed() {
        assertTrue(ArchiveType.isExistingSection(section("TV", "/TV")));
    }

    @Test
    void emptyStandInOfConfSectionManagerIsNotASection() {
        assertFalse(ArchiveType.isExistingSection(section("", "/")));
    }

    @Test
    void rootStandInOfDefaultSectionManagerIsNotASection() {
        // the root's name is "/", so the default section manager's fallback for an unknown name is not empty
        assertFalse(ArchiveType.isExistingSection(section("/", "/")));
    }
}
