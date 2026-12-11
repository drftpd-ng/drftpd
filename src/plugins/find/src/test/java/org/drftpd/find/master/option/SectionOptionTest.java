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
package org.drftpd.find.master.option;

import org.drftpd.master.commands.ImproperUsageException;
import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.sections.SectionManagerInterface;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SectionOptionTest {

    private record StubSection(String name, DirectoryHandle base) implements SectionInterface {
        public DirectoryHandle getBaseDirectory() { return base; }
        public DirectoryHandle getCurrentDirectory() { return base; }
        public Set<DirectoryHandle> getDirectories() { return Set.of(base); }
        public String getName() { return name; }
        public String getColor() { return "0"; }
    }

    /** Behaves like SectionManager: unknown names get the unnamed placeholder rooted at "/". */
    private static SectionManagerInterface manager() {
        SectionInterface movies = new StubSection("MOVIES", new DirectoryHandle("/MOVIES"));
        SectionInterface placeholder = new StubSection("", new DirectoryHandle("/"));
        return new SectionManagerInterface() {
            public Collection<SectionInterface> getSections() { return Set.of(movies); }
            public Map<String, SectionInterface> getSectionsMap() { return Map.of("MOVIES", movies); }
            public SectionInterface getSection(String s) { return s.equals("MOVIES") ? movies : placeholder; }
            public void reload() { }
            public SectionInterface lookup(DirectoryHandle dir) { return placeholder; }
        };
    }

    @Test
    public void knownSectionResolvesToItsBaseDirectory() throws ImproperUsageException {
        assertEquals("/MOVIES", SectionOption.sectionBaseDirectory(manager(), "MOVIES").getPath());
    }

    @Test
    public void unknownSectionIsRejectedInsteadOfSearchingTheWholeSite() {
        ImproperUsageException e = assertThrows(ImproperUsageException.class,
                () -> SectionOption.sectionBaseDirectory(manager(), "TYPO"));
        assertTrue(e.getMessage().contains("TYPO"), e.getMessage());
    }
}
