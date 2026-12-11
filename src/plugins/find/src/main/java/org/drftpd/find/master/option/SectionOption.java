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

import org.drftpd.find.master.FindSettings;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.ImproperUsageException;
import org.drftpd.master.indexation.AdvancedSearchParams;
import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.sections.SectionManagerInterface;
import org.drftpd.master.vfs.DirectoryHandle;

import java.util.Map;

/**
 * @author scitz0
 * @version $Id$
 */
public class SectionOption implements OptionInterface {

    private final Map<String, String> _options = Map.of(
            "section", "<Section name> # Search only in specified section"
    );

    @Override
    public Map<String, String> getOptions() {
        return _options;
    }

    @Override
    public void executeOption(String option, String[] args, AdvancedSearchParams params, FindSettings settings) throws ImproperUsageException {
        if (args == null) {
            throw new ImproperUsageException("Missing argument for " + option + " option");
        }
        settings.setDirectoryHandle(sectionBaseDirectory(GlobalContext.getGlobalContext().getSectionManager(), args[0]));
    }

    /**
     * Both section managers answer an unknown name with a section whose base directory is the site root
     * (conf: an unnamed placeholder, def: the root directory itself, named "/"), which would silently widen the
     * search (and any -wipe/-nuke action) to the whole site. Reject a section whose name is not the one asked for.
     */
    static DirectoryHandle sectionBaseDirectory(SectionManagerInterface sectionManager, String name) throws ImproperUsageException {
        SectionInterface section = sectionManager.getSection(name);
        if (section != null && section.getName().equalsIgnoreCase(name)) {
            return section.getBaseDirectory();
        }
        // the conf section manager looks names up with case: "-section movies" must still find MOVIES
        for (SectionInterface candidate : sectionManager.getSections()) {
            if (candidate.getName().equalsIgnoreCase(name)) {
                return candidate.getBaseDirectory();
            }
        }
        throw new ImproperUsageException("Unknown section: " + name);
    }
}
