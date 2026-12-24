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
package org.drftpd.rulescheck.master.rules;

import org.drftpd.rulescheck.master.rules.RegexBudget.NoResultException;

import java.util.List;
import java.util.regex.Pattern;

/**
 * File name globs separated by spaces, as {@code *.rar *.r[0-9][0-9]}.
 *
 * @param text     the globs as written in the rule file
 * @param patterns the same, compiled
 */
record Globs(String text, List<Pattern> patterns) {

    boolean match(String name, RegexBudget regex) throws NoResultException {
        for (Pattern pattern : patterns) {
            if (regex.matches(pattern, name)) {
                return true;
            }
        }
        return false;
    }
}
