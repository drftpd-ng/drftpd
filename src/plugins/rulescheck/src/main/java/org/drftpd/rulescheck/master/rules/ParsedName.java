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

import java.util.List;

/**
 * A release name split by {@link NameParser}.
 *
 * @param name        the whole name
 * @param group       the text after the last '-', null if there is none
 * @param title       the tokens before the anchor, joined with '.'; never classified
 * @param anchorFound whether the anchor the rule set asks for is in the name (always true for {@link Anchor#NONE})
 * @param tags        what follows the anchor; empty when the anchor was not found
 */
public record ParsedName(String name, String group, String title, boolean anchorFound, List<Tag> tags) {

    /** What separates the title from the tags */
    public enum Anchor {
        /** S01E02, S01, 1x02 or a date (2026.12.18) */
        EPISODE("episode (S01E02, S01, 1x02 or a date)"),
        /** 1900 up to next year */
        YEAR("year"),
        /** There is no title, every token is a tag */
        NONE("anchor");

        private final String _description;

        Anchor(String description) {
            _description = description;
        }

        String description() {
            return _description;
        }
    }

    /**
     * @param text      the text in the name
     * @param wordClass the vocabulary class, null if the text is in no vocabulary
     */
    public record Tag(String text, String wordClass) {
    }
}
