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

/**
 * A rule file is not valid. The message starts with {@code file:line}, or only the file when no line applies.
 */
@SuppressWarnings("serial")
public class RuleFileException extends Exception {

    private final int _line;

    /**
     * @param line the line of the problem, 0 when it is not about one line
     */
    public RuleFileException(String file, int line, String problem) {
        super((line > 0 ? file + ":" + line : file) + ": " + problem);
        _line = line;
    }

    public int getLine() {
        return _line;
    }
}
