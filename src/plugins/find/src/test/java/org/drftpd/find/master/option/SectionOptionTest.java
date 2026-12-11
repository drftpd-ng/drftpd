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

    /** Behaves like the conf SectionManager: unknown names get the unnamed placeholder rooted at "/". */
    private static SectionManagerInterface manager() {
        return manager(new StubSection("", new DirectoryHandle("/")));
    }

    /** placeholder: what getSection() answers for an unknown name */
    private static SectionManagerInterface manager(SectionInterface placeholder) {
        SectionInterface movies = new StubSection("MOVIES", new DirectoryHandle("/MOVIES"));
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

    /** The def SectionManager answers an unknown name with the root directory itself, named "/" */
    @Test
    public void unknownSectionOfTheDefSectionManagerIsRejected() {
        SectionInterface root = new StubSection("/", new DirectoryHandle("/"));
        assertThrows(ImproperUsageException.class, () -> SectionOption.sectionBaseDirectory(manager(root), "TYPO"));
    }

    @Test
    public void sectionNameIsMatchedWithoutCase() throws ImproperUsageException {
        SectionInterface movies = new StubSection("MOVIES", new DirectoryHandle("/MOVIES"));
        SectionManagerInterface m = new SectionManagerInterface() {
            public Collection<SectionInterface> getSections() { return Set.of(movies); }
            public Map<String, SectionInterface> getSectionsMap() { return Map.of("MOVIES", movies); }
            public SectionInterface getSection(String s) { return movies; }
            public void reload() { }
            public SectionInterface lookup(DirectoryHandle dir) { return movies; }
        };
        assertEquals("/MOVIES", SectionOption.sectionBaseDirectory(m, "movies").getPath());
    }

    /** The conf SectionManager looks names up by exact key: "movies" must still find MOVIES, not fail */
    @Test
    public void sectionNameIsMatchedWithoutCaseByAnExactKeyManager() throws ImproperUsageException {
        assertEquals("/MOVIES", SectionOption.sectionBaseDirectory(manager(), "movies").getPath());
        assertEquals("/MOVIES", SectionOption.sectionBaseDirectory(manager(new StubSection("/", new DirectoryHandle("/"))), "Movies").getPath());
    }
}
